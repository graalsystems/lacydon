package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.common.FreemarkerRenderer;
import graal.systems.system.adapter.DedicatedEngineCatalogAdapter;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static graal.systems.system.scheduler.k8s.DedicatedSqlEngineTemplateComplianceTest.load;
import static graal.systems.system.scheduler.k8s.DedicatedSqlEngineTemplateComplianceTest.model;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * ADR 0133: what a dedicated Trino is rendered with when it asks graal-api before reading, and that an engine which does
 * not ask is rendered byte for byte as before (the {@code .golden} files were written by the templates of before).
 */
class DedicatedEngineDecisionsTemplateTest {

    private static final String URL = "http://platform/api/v1/lake-decisions/t/dwh";
    private static final String KEY = String.join("-", "decision", "dummy", "of", "test");
    private static final Path GOLDEN = Path.of("src/test/resources/lake/templates");

    private final FreemarkerRenderer renderer = new FreemarkerRenderer(Optional.empty());

    private static Map<String, Object> root(String role, boolean decisions, Map<String, String> secret) {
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
        iceberg.put("writer", DedicatedEngineCatalogAdapter.WRITER_USER);
        iceberg.put("reader", DedicatedEngineCatalogAdapter.READER_USER);
        iceberg.put("apiPort", 8080);
        secret.put("password.db", Base64.getEncoder().encodeToString("graal_ro:x\n".getBytes(StandardCharsets.UTF_8)));
        Set<String> destinations = new LinkedHashSet<>(List.of("192.0.2.20:443"));
        KubernetesManagedSqlEngineSchedulerAdapter.withIcebergCatalog(root, secret, new DedicatedEngineCatalogAdapter.Resolved(
                iceberg, "c:x", "xxxxxxxx", "xxxxxxxx", destinations,
                decisions ? new DedicatedEngineCatalogAdapter.Decisions(URL, KEY) : null));
        return root;
    }

    @ParameterizedTest(name = "{0} {1}")
    @CsvSource({"dwh.configmap.yaml.ftl,coordinator", "dwh.deployment.yaml.ftl,coordinator", "dwh.deployment.yaml.ftl,worker"})
    @DisplayName("without decisions, nothing changes")
    void offRendersAsBefore(String template, String role) throws IOException {
        String rendered = this.renderer.renderFromTemplateAsString(template, root(role, false, new LinkedHashMap<>()));
        Path golden = GOLDEN.resolve(template.replace(".yaml.ftl", "") + "-" + role + ".golden");
        assertThat(rendered).isEqualTo(Files.readString(golden));
    }

    @Test
    @DisplayName("with decisions: both access controls, the four addresses, the key from the Secret only")
    @SuppressWarnings("unchecked")
    void onConfiguresTheEngineToAsk() {
        Map<String, String> secret = new LinkedHashMap<>();
        Map<String, Object> root = root("coordinator", true, secret);
        String config = this.renderer.renderFromTemplateAsString("dwh.configmap.yaml.ftl", root);
        Map<String, Object> data = (Map<String, Object>) load(config).get("data");

        assertThat((String) data.get("config-coordinator.properties")).contains(
                "access-control.config-files=/etc/trino/access-control.properties,/etc/trino/access-control-opa.properties");
        assertThat(((String) data.get("access-control-opa.properties")).lines()).contains("access-control.name=opa",
                "opa.policy.uri=" + URL + "/allow", "opa.policy.batched-uri=" + URL + "/batch",
                "opa.policy.row-filters-uri=" + URL + "/rows", "opa.policy.batch-column-masking-uri=" + URL + "/masks",
                "opa.context-file=/etc/graal-auth/opa-context.properties", "opa.allow-permission-management-operations=false");
        assertThat(config).doesNotContain(KEY);
        assertThat(new String(Base64.getDecoder().decode(secret.get(DedicatedEngineCatalogAdapter.DECISIONS_KEY)), StandardCharsets.UTF_8))
                .isEqualTo("graal.key=" + KEY + "\n");
        assertThat(root.toString()).doesNotContain(KEY);
        assertThat(this.renderer.renderFromTemplateAsString("dwh.deployment.yaml.ftl", root))
                .contains("path: access-control-opa.properties", "path: opa-context.properties").doesNotContain(KEY);
    }

    @Test
    @DisplayName("with decisions: the accounts only take a session that says who reads, and the rights are the session's")
    @SuppressWarnings("unchecked")
    void onMovesTheRightsToTheSessions() {
        Map<String, Object> data = (Map<String, Object>) load(this.renderer.renderFromTemplateAsString("dwh.configmap.yaml.ftl",
                root("coordinator", true, new LinkedHashMap<>()))).get("data");
        JsonNode rules = JsonMapper.builder().build().readTree((String) data.get("rules.json"));

        // Nothing of the lake is granted to the accounts themselves: only to the session users.
        for (String section : List.of("catalogs", "tables")) {
            rules.get(section).forEach(rule -> {
                if (rule.has("catalog") && "iceberg".equals(rule.get("catalog").asString())) {
                    assertThat(rule.get("user").asString()).isIn("(lake|plan)~.*", "lakew~.*");
                }
            });
        }
        assertThat(rules.get("tables").toString())
                .contains("{\"user\":\"(lake|plan)~.*\",\"catalog\":\"iceberg\",\"schema\":\"t_acme\",\"privileges\":[\"SELECT\"]}")
                .contains("{\"user\":\"lakew~.*\",\"catalog\":\"iceberg\",\"schema\":\"t_acme\",\"privileges\":[\"SELECT\",\"INSERT\",\"OWNERSHIP\"]}");
        List<JsonNode> impersonation = rules.get("impersonation").valueStream().toList();
        assertThat(impersonation).hasSize(3);
        assertThat(impersonation.get(0).toString())
                .isEqualTo("{\"original_user\":\"graal_reader\",\"new_user\":\"(lake|plan)~.*\",\"allow\":true}");
        assertThat(impersonation.get(1).toString())
                .isEqualTo("{\"original_user\":\"graal_writer\",\"new_user\":\"lakew~.*\",\"allow\":true}");
        assertThat(impersonation.get(2).get("allow").asBoolean()).isFalse();
    }
}
