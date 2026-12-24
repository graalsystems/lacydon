package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.adapter.DedicatedEngineCatalogAdapter;
import graal.systems.common.FreemarkerRenderer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static graal.systems.system.scheduler.k8s.DedicatedSqlEngineTemplateComplianceTest.at;
import static graal.systems.system.scheduler.k8s.DedicatedSqlEngineTemplateComplianceTest.load;
import static graal.systems.system.scheduler.k8s.DedicatedSqlEngineTemplateComplianceTest.model;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * The rendered {@code iceberg} catalog of a DEDICATED Trino (ADR 0104, lot 2, D2): bounds of the reader account and
 * the writer account on the tenant's schema, no clear-text secret in the manifests, egress = graal-api relay + RGW as /32.
 */
class DedicatedIcebergCatalogTemplateTest {

    private static final String CREDENTIAL_PLAIN = "t~engine-x:" + String.join("-", "secret", "dummy", "of", "test");
    private static final String WRITER_PLAIN = String.join("-", "write", "dummy", "of", "test");
    private static final String READER_PLAIN = String.join("-", "read", "dummy", "of", "test");

    private final FreemarkerRenderer renderer = new FreemarkerRenderer(Optional.empty());

    private Map<String, Object> icebergModel(String role) {
        Map<String, Object> root = model("trino", role);
        Map<String, Object> iceberg = new LinkedHashMap<>();
        iceberg.put("catalog", "iceberg");
        iceberg.put("uri", "https://api.example.org/iceberg/t/polaris");
        iceberg.put("warehouse", "graal");
        iceberg.put("oauthUri", "https://api.example.org/iceberg/t/v1/oauth/tokens");
        iceberg.put("scope", "polaris");
        iceberg.put("schema", "t_acme");
        iceberg.put("s3Endpoint", "https://rgw.example.org");
        iceberg.put("s3Region", "us-east-1");
        iceberg.put("pathStyle", true);
        iceberg.put("writer", "graal_writer");
        iceberg.put("reader", "graal_reader");
        iceberg.put("apiPort", 8080);
        Map<String, String> secret = new LinkedHashMap<>();
        secret.put("password.db", java.util.Base64.getEncoder().encodeToString("graal_ro:$2y$10$abcdefghijklmnopqrstuv".getBytes()));
        Set<String> destinations = new LinkedHashSet<>(List.of("192.0.2.20:443"));
        KubernetesManagedSqlEngineSchedulerAdapter.withIcebergCatalog(root, secret,
                new DedicatedEngineCatalogAdapter.Resolved(iceberg, CREDENTIAL_PLAIN, WRITER_PLAIN, READER_PLAIN, destinations));
        assertThat(secret).containsKey(DedicatedEngineCatalogAdapter.CREDENTIAL_KEY);
        assertThat(new String(java.util.Base64.getDecoder().decode(secret.get("password.db")))).contains("graal_writer:$2");
        // graal-api's internal read account: only its hash goes to the engine
        assertThat(new String(java.util.Base64.getDecoder().decode(secret.get("password.db")))).contains("graal_reader:$2");
        assertThat(secret.toString()).doesNotContain(WRITER_PLAIN).doesNotContain(READER_PLAIN);
        return root;
    }

    @Test
    @DisplayName("iceberg: read-only reader, write account bounded to the tenant schema, secret outside the ConfigMap")
    @SuppressWarnings("unchecked")
    void rightsAreBoundedToTheTenantSchema() {
        String config = this.renderer.renderFromTemplateAsString("dwh.configmap.yaml.ftl", icebergModel("coordinator"));
        Map<String, Object> data = (Map<String, Object>) load(config).get("data");
        assertThat((String) data.get("iceberg.properties")).contains("connector.name=iceberg", "iceberg.catalog.type=rest",
                "iceberg.rest-catalog.vended-credentials-enabled=true", "iceberg.rest-catalog.oauth2.scope=polaris",
                "oauth2.credential=${ENV:ICEBERG_CREDENTIAL}");
        String rules = (String) data.get("rules.json");
        assertThat(rules).contains("\"user\": \"graal_writer\", \"catalog\": \"iceberg\", \"schema\": \"t_acme\", "
                        + "\"privileges\": [\"SELECT\", \"INSERT\", \"OWNERSHIP\"]")
                .doesNotContain("\"schema\": \"t_other\"").doesNotContain("DELETE").doesNotContain("UPDATE");
        // the read-only account NEVER gets the lake (its password leaves graal)
        assertThat(rules).doesNotContain("\"catalog\": \"iceberg\", \"privileges\": [\"SELECT\"]");
        assertThat(rules).doesNotContain("(iceberg").doesNotContain("|iceberg");
        // graal_reader (graal-api reading the lake, after /catalog/read): SELECT only, on the tenant's schema, never a write
        assertThat(rules).contains("\"user\": \"graal_reader\", \"catalog\": \"iceberg\", \"allow\": \"read-only\"",
                "\"user\": \"graal_reader\", \"catalog\": \"iceberg\", \"schema\": \"t_acme\", \"privileges\": [\"SELECT\"]");
        assertThat(rules).doesNotContain("\"user\": \"graal_reader\", \"catalog\": \"iceberg\", \"schema\": \"t_acme\", \"privileges\": [\"SELECT\", ");
        assertThat(config).doesNotContain(CREDENTIAL_PLAIN).doesNotContain(WRITER_PLAIN);
        // ADR 0135: nobody lowers the engine's 7-day floor of expire_snapshots and remove_orphan_files
        assertThat(rules).contains("\"property\": \"(expire_snapshots_min_retention|remove_orphan_files_min_retention)\", \"allow\": false");
    }

    @Test
    @DisplayName("iceberg: the id comes from the Secret (secretKeyRef), on the coordinator as on the workers")
    void theCredentialComesFromTheSecret() {
        for (String role : List.of("coordinator", "worker")) {
            String deployment = this.renderer.renderFromTemplateAsString("dwh.deployment.yaml.ftl", icebergModel(role));
            assertThat(deployment).as(role).contains("ICEBERG_CREDENTIAL", "key: iceberg-credential", "path: catalog/iceberg.properties")
                    .doesNotContain(CREDENTIAL_PLAIN).doesNotContain(WRITER_PLAIN);
        }
    }

    @Test
    @DisplayName("iceberg: NetworkPolicy = DNS + engine + graal-api relay + RGW as /32, nothing else")
    @SuppressWarnings("unchecked")
    void egressIsTheRelayAndTheS3EndpointOnly() {
        Map<String, Object> root = icebergModel("coordinator");
        root.put("platformApiLabels", Map.of("app", "graal-api"));
        root.put("platformNamespace", "graal");
        Map<String, Object> policy = load(this.renderer.renderFromTemplateAsString("dwh.network-policies.yaml.ftl", root));
        List<Map<String, Object>> egress = (List<Map<String, Object>>) at(policy, "spec").get("egress");
        assertThat(egress).hasSize(4);
        assertThat(egress.get(2).toString()).contains("app=graal-api").contains("port=8080");
        assertThat(egress.get(3).toString()).contains("cidr=192.0.2.20/32").contains("port=443");
        assertThat(policy.toString()).doesNotContain("0.0.0.0");
    }

    @Test
    @DisplayName("iceberg: without a catalog, no iceberg rule or egress")
    @SuppressWarnings("unchecked")
    void withoutTheCatalogNothingIcebergIsRendered() {
        String config = this.renderer.renderFromTemplateAsString("dwh.configmap.yaml.ftl", model("trino", "coordinator"));
        Map<String, Object> data = (Map<String, Object>) load(config).get("data");
        assertThat(data).doesNotContainKey("iceberg.properties");
        assertThat((String) data.get("rules.json")).doesNotContain("graal_writer");
    }
}
