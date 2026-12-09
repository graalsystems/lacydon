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
import graal.systems.k8s.NamespaceUtils;
import graal.systems.system.DataWarehouse;
import graal.systems.system.ExternalDataWarehouseOptions;
import graal.systems.system.MariaDBOptions;
import graal.systems.system.MySQLOptions;
import graal.systems.system.PostgreSQLOptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Les objets d'un entrepôt GÉRÉ (ADR 0100) : StatefulSet PSA restricted, images Harbor, politique de rétention
 * {@code Retain}, Service ClusterIP, NetworkPolicy d'entrée (graal-api et le namespace), aucun Secret ni
 * ServiceAccount dans un gabarit. Le YAML est PARSÉ, pas cherché par chaînes.
 */
class ManagedDatabaseTemplateComplianceTest {

    static final String DW_ID = "7a1b2c3d-4e5f-6071-8293-a4b5c6d7e8f9";
    static final String NAMESPACE = "equipe-data";

    private final FreemarkerRenderer renderer = new FreemarkerRenderer(Optional.empty());

    static KubernetesManagedDatabaseSchedulerAdapter adapter() {
        NamespaceUtils namespaces = new NamespaceUtils();
        namespaces.setRunNamespace("graal-run");
        return new KubernetesManagedDatabaseSchedulerAdapter(null, new FreemarkerRenderer(Optional.empty()), null, null, namespaces,
                RunNetworkPolicies.defaults(),
                "registry.example.com/dockerhub-proxy/library/postgres:17",
                "registry.example.com/dockerhub-proxy/library/mysql:8.4",
                "registry.example.com/dockerhub-proxy/library/mariadb:11.4");
    }

    static DataWarehouse dataWarehouse(String engine) {
        DataWarehouse dw = new DataWarehouse();
        dw.setId(DW_ID);
        dw.setName("entrepot");
        dw.setType("managed");
        dw.setInfrastructureId("infra-1");
        ExternalDataWarehouseOptions options = switch (engine) {
            case "postgresql" -> new PostgreSQLOptions();
            case "mysql" -> new MySQLOptions();
            default -> new MariaDBOptions();
        };
        options.setInstanceType(TemplateModels.INSTANCE_TYPE);
        options.setStorageSize("20Gi");
        options.setStorageClass("fast");
        options.setDatabase("graal");
        dw.setOptions(options);
        return dw;
    }

    private Map<String, Object> model(String engine) {
        return adapter().modelFor(TemplateModels.tenant(), dataWarehouse(engine),
                TemplateModels.instanceTypes().get(TemplateModels.INSTANCE_TYPE), NAMESPACE);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> load(String yaml) {
        return (Map<String, Object>) new Yaml(new SafeConstructor(new LoaderOptions())).load(yaml);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> at(Map<String, Object> map, String... path) {
        Map<String, Object> current = map;
        for (String key : path) {
            current = (Map<String, Object>) current.get(key);
        }
        return current;
    }

    @ParameterizedTest(name = "{0} : StatefulSet PSA restricted, image Harbor, Retain, volume, aucun jeton de ServiceAccount")
    @ValueSource(strings = {"postgresql", "mysql", "mariadb"})
    @SuppressWarnings("unchecked")
    void theStatefulSetIsRestricted(String engine) {
        Map<String, Object> sts = load(this.renderer.renderFromTemplateAsString("datawarehouse.statefulset.yaml.ftl", model(engine)));
        assertThat(sts.get("kind")).isEqualTo("StatefulSet");
        assertThat(at(sts, "metadata")).containsEntry("namespace", NAMESPACE);
        assertThat(at(sts, "spec")).containsEntry("replicas", 1);
        assertThat(at(sts, "spec", "persistentVolumeClaimRetentionPolicy")).containsEntry("whenDeleted", "Retain")
                .containsEntry("whenScaled", "Retain");

        Map<String, Object> pod = at(sts, "spec", "template", "spec");
        assertThat(pod).containsEntry("automountServiceAccountToken", false).doesNotContainKey("imagePullSecrets")
                .doesNotContainKey("hostNetwork").doesNotContainKey("hostPID");
        Map<String, Object> podSecurity = (Map<String, Object>) pod.get("securityContext");
        assertThat(podSecurity).containsEntry("runAsNonRoot", true);
        assertThat((Map<String, Object>) podSecurity.get("seccompProfile")).containsEntry("type", "RuntimeDefault");
        // emptyDir everywhere, plus TWO Secret volumes: the init script that creates the read-only account, and the TLS
        // certificate and key (ADR 0100, follow-up of lot 1) in 0600 — the kubelet adds the fsGroup read (0640 root:999),
        // which postgres accepts for a root-owned key; nothing for "others".
        List<Map<String, Object>> volumes = (List<Map<String, Object>>) pod.get("volumes");
        assertThat(volumes).allSatisfy(v -> assertThat(v).doesNotContainKey("hostPath").doesNotContainKey("configMap"));
        assertThat(volumes).filteredOn(v -> v.containsKey("secret")).extracting(v -> v.get("name")).containsExactly("init", "tls");
        assertThat(volumes).filteredOn(v -> "tls".equals(v.get("name"))).singleElement().satisfies(v -> {
            Map<String, Object> secret = (Map<String, Object>) v.get("secret");
            assertThat(secret).containsEntry("secretName", KubernetesManagedDatabaseSchedulerAdapter.tlsSecretName(DW_ID))
                    .containsEntry("defaultMode", 0600);
            assertThat((List<Map<String, Object>>) secret.get("items")).extracting(i -> i.get("key")).containsExactly("tls.crt", "tls.key");
        });
        assertThat((Integer) podSecurity.get("fsGroup")).isEqualTo(999);

        List<Map<String, Object>> containers = (List<Map<String, Object>>) pod.get("containers");
        // The engine, and the migration account's reconciler (ADR 0100, addendum of 2026-11-12): both restricted.
        assertThat(containers).extracting(c -> c.get("name")).containsExactly("database", "accounts");
        assertThat(containers).allSatisfy(c -> {
            assertThat((String) c.get("image")).startsWith("registry.example.com/");
            Map<String, Object> security = (Map<String, Object>) c.get("securityContext");
            assertThat(security).containsEntry("allowPrivilegeEscalation", false).containsEntry("privileged", false);
            assertThat(Boolean.TRUE.equals(security.get("readOnlyRootFilesystem"))).isTrue();
            assertThat((Map<String, Object>) security.get("capabilities")).containsEntry("drop", List.of("ALL"));
            assertThat((Map<String, Object>) security.get("seccompProfile")).containsEntry("type", "RuntimeDefault");
            Map<String, Object> resources = (Map<String, Object>) c.get("resources");
            assertThat((Map<String, Object>) resources.get("limits")).containsKey("cpu").containsKey("memory");
        });
        Map<String, Object> container = containers.get(0);

        // Le mot de passe vient d'un secretKeyRef, jamais d'une valeur littérale.
        List<Map<String, Object>> env = (List<Map<String, Object>>) container.get("env");
        // Two: the superuser's and the read-only account's.
        assertThat(env).filteredOn(e -> String.valueOf(e.get("name")).contains("PASSWORD")).hasSize(2)
                .allSatisfy(e -> assertThat(e).doesNotContainKey("value").containsKey("valueFrom"));

        List<Map<String, Object>> claims = (List<Map<String, Object>>) at(sts, "spec").get("volumeClaimTemplates");
        assertThat(claims).singleElement().satisfies(c -> {
            assertThat(at(c, "metadata")).containsEntry("name", "data");
            assertThat(at(c, "spec")).containsEntry("storageClassName", "fast");
            assertThat(at(c, "spec", "resources", "requests")).containsEntry("storage", "20Gi");
        });
    }

    @ParameterizedTest(name = "{0} : TLS — le serveur lit son certificat et sa clé du volume tls, en lecture seule")
    @ValueSource(strings = {"postgresql", "mysql", "mariadb"})
    @SuppressWarnings("unchecked")
    void theEngineServesTls(String engine) {
        Map<String, Object> sts = load(this.renderer.renderFromTemplateAsString("datawarehouse.statefulset.yaml.ftl", model(engine)));
        Map<String, Object> container = ((List<Map<String, Object>>) at(sts, "spec", "template", "spec").get("containers")).get(0);
        List<String> args = (List<String>) container.get("args");
        String crt = KubernetesManagedDatabaseSchedulerAdapter.TLS_PATH + "/tls.crt";
        String key = KubernetesManagedDatabaseSchedulerAdapter.TLS_PATH + "/tls.key";
        switch (engine) {
            // args replaces the image's CMD: its first word comes back first (the entrypoint keys on it).
            case "postgresql" -> assertThat(args).containsExactly("postgres", "-c", "hba_file=" + KubernetesManagedDatabaseSchedulerAdapter.PG_HBA_PATH
                    + "/pg_hba.conf", "-c", "ssl=on", "-c", "ssl_cert_file=" + crt, "-c", "ssl_key_file=" + key);
            case "mysql" -> assertThat(args).containsExactly("mysqld", "--ssl-cert=" + crt, "--ssl-key=" + key);
            default -> assertThat(args).containsExactly("mariadbd", "--ssl-cert=" + crt, "--ssl-key=" + key);
        }
        assertThat((List<Map<String, Object>>) container.get("volumeMounts")).filteredOn(m -> "tls".equals(m.get("name"))).singleElement()
                .satisfies(m -> assertThat(m).containsEntry("mountPath", KubernetesManagedDatabaseSchedulerAdapter.TLS_PATH).containsEntry("readOnly", true));
    }

    @Test
    @DisplayName("modèle sans TLS (l'entrepôt du lot 1, que la reprise migre) : ni options TLS, ni volume tls ; le pg_hba.conf de la plateforme reste")
    @SuppressWarnings("unchecked")
    void theLegacyModelHasNoTls() {
        Map<String, Object> model = adapter().model(TemplateModels.tenant(), dataWarehouse("postgresql"),
                TemplateModels.instanceTypes().get(TemplateModels.INSTANCE_TYPE), NAMESPACE, 1, false);
        Map<String, Object> sts = load(this.renderer.renderFromTemplateAsString("datawarehouse.statefulset.yaml.ftl", model));
        Map<String, Object> pod = at(sts, "spec", "template", "spec");
        assertThat((List<String>) ((List<Map<String, Object>>) pod.get("containers")).get(0).get("args"))
                .containsExactly("postgres", "-c", "hba_file=" + KubernetesManagedDatabaseSchedulerAdapter.PG_HBA_PATH + "/pg_hba.conf");
        for (String engine : List.of("mysql", "mariadb")) {
            Map<String, Object> plain = adapter().model(TemplateModels.tenant(), dataWarehouse(engine),
                    TemplateModels.instanceTypes().get(TemplateModels.INSTANCE_TYPE), NAMESPACE, 1, false);
            Map<String, Object> plainPod = at(load(this.renderer.renderFromTemplateAsString("datawarehouse.statefulset.yaml.ftl", plain)),
                    "spec", "template", "spec");
            assertThat(((List<Map<String, Object>>) plainPod.get("containers")).get(0)).doesNotContainKey("args");
        }
        assertThat((List<Map<String, Object>>) pod.get("volumes")).noneSatisfy(v -> assertThat(v.get("name")).isEqualTo("tls"));
        // Nor the accounts container: the database of lot 1 had no migration account.
        assertThat((List<Map<String, Object>>) pod.get("containers")).singleElement().satisfies(c -> assertThat(c).containsEntry("name", "database"));
    }

    @ParameterizedTest(name = "PostgreSQL, TLS {0} : boucle locale fermée — hba_file de la plateforme (downwardAPI, lecture seule), aucune règle trust, initdb en scram")
    @ValueSource(booleans = {true, false})
    @SuppressWarnings("unchecked")
    void postgresqlNeverTrustsTheLoopback(boolean tls) {
        Map<String, Object> model = adapter().model(TemplateModels.tenant(), dataWarehouse("postgresql"),
                TemplateModels.instanceTypes().get(TemplateModels.INSTANCE_TYPE), NAMESPACE, 1, tls);
        Map<String, Object> sts = load(this.renderer.renderFromTemplateAsString("datawarehouse.statefulset.yaml.ftl", model));
        Map<String, Object> template = at(sts, "spec", "template");
        // The file the server reads is the annotation's value, written by the kubelet (downwardAPI): parsed here line by line.
        String hba = (String) at(template, "metadata", "annotations").get(KubernetesManagedDatabaseSchedulerAdapter.PG_HBA_ANNOTATION);
        assertThat(hba).isEqualTo(KubernetesManagedDatabaseSchedulerAdapter.pgHbaConf());
        List<List<String>> rules = hba.lines().map(String::strip).filter(l -> !l.isEmpty() && !l.startsWith("#"))
                .map(l -> List.of(l.split("\\s+"))).toList();
        // Every rule ends in scram-sha-256 — never trust, peer, ident, password or md5 — and the socket and both loopbacks are covered.
        assertThat(rules).isNotEmpty().allSatisfy(r -> assertThat(r.get(r.size() - 1)).isEqualTo("scram-sha-256"));
        assertThat(rules).anySatisfy(r -> assertThat(r).containsExactly("local", "all", "all", "scram-sha-256"))
                .anySatisfy(r -> assertThat(r).containsExactly("host", "all", "all", "127.0.0.1/32", "scram-sha-256"))
                .anySatisfy(r -> assertThat(r).containsExactly("host", "all", "all", "::1/128", "scram-sha-256"));
        assertThat(rules).noneSatisfy(r -> assertThat(r).contains("replication"));
        assertThat(hba).matches("\\p{ASCII}*");

        Map<String, Object> pod = at(template, "spec");
        Map<String, Object> hbaVolume = ((List<Map<String, Object>>) pod.get("volumes")).stream()
                .filter(v -> "hba".equals(v.get("name"))).findFirst().orElseThrow();
        Map<String, Object> downward = (Map<String, Object>) hbaVolume.get("downwardAPI");
        assertThat(downward).containsEntry("defaultMode", 0444);
        assertThat((List<Map<String, Object>>) downward.get("items")).singleElement().satisfies(item -> {
            assertThat(item).containsEntry("path", "pg_hba.conf");
            assertThat((Map<String, Object>) item.get("fieldRef"))
                    .containsEntry("fieldPath", "metadata.annotations['" + KubernetesManagedDatabaseSchedulerAdapter.PG_HBA_ANNOTATION + "']");
        });
        List<Map<String, Object>> containers = (List<Map<String, Object>>) pod.get("containers");
        Map<String, Object> database = containers.get(0);
        assertThat((List<String>) database.get("args")).startsWith("postgres", "-c",
                "hba_file=" + KubernetesManagedDatabaseSchedulerAdapter.PG_HBA_PATH + "/pg_hba.conf");
        assertThat((List<Map<String, Object>>) database.get("volumeMounts")).filteredOn(m -> "hba".equals(m.get("name"))).singleElement()
                .satisfies(m -> assertThat(m).containsEntry("mountPath", KubernetesManagedDatabaseSchedulerAdapter.PG_HBA_PATH).containsEntry("readOnly", true));
        // The accounts container never mounts it (it connects with a password over TCP).
        assertThat(containers).filteredOn(c -> !"database".equals(c.get("name"))).allSatisfy(c ->
                assertThat((List<Map<String, Object>>) c.get("volumeMounts")).noneSatisfy(m -> assertThat(m.get("name")).isEqualTo("hba")));
        List<Map<String, Object>> env = (List<Map<String, Object>>) database.get("env");
        assertThat(env).filteredOn(e -> "POSTGRES_INITDB_ARGS".equals(e.get("name"))).singleElement()
                .satisfies(e -> assertThat(e).containsEntry("value", "--auth-local=scram-sha-256 --auth-host=scram-sha-256"));
        // POSTGRES_HOST_AUTH_METHOD=trust would reopen the volume's own file: never rendered.
        assertThat(env).noneSatisfy(e -> assertThat(e.get("name")).isEqualTo("POSTGRES_HOST_AUTH_METHOD"));
    }

    @ParameterizedTest(name = "{0} : ni pg_hba.conf, ni annotation, ni volume hba (aucun compte sans mot de passe dans ces images, mesuré)")
    @ValueSource(strings = {"mysql", "mariadb"})
    @SuppressWarnings("unchecked")
    void mysqlFamilyHasNoHbaFile(String engine) {
        Map<String, Object> template = at(load(this.renderer.renderFromTemplateAsString("datawarehouse.statefulset.yaml.ftl", model(engine))),
                "spec", "template");
        assertThat(at(template, "metadata")).doesNotContainKey("annotations");
        assertThat((List<Map<String, Object>>) at(template, "spec").get("volumes")).noneSatisfy(v -> assertThat(v.get("name")).isEqualTo("hba"));
    }

    @ParameterizedTest(name = "{0} : compte de migration — conteneur accounts, mots de passe par secretKeyRef, aucune sonde, script sans secret")
    @ValueSource(strings = {"postgresql", "mysql", "mariadb"})
    @SuppressWarnings("unchecked")
    void theAccountsContainerReconcilesTheMigrationAccount(String engine) {
        Map<String, Object> sts = load(this.renderer.renderFromTemplateAsString("datawarehouse.statefulset.yaml.ftl", model(engine)));
        Map<String, Object> pod = at(sts, "spec", "template", "spec");
        Map<String, Object> accounts = ((List<Map<String, Object>>) pod.get("containers")).stream()
                .filter(c -> "accounts".equals(c.get("name"))).findFirst().orElseThrow();
        // No probe: a missing migration account never makes the database pod not ready (nor the database `failed`).
        assertThat(accounts).doesNotContainKeys("readinessProbe", "livenessProbe", "startupProbe", "ports");
        assertThat((List<String>) accounts.get("command")).containsExactly("/bin/bash", "-c");
        String script = ((List<String>) accounts.get("args")).get(0);
        assertThat(script).isEqualTo(KubernetesManagedDatabaseSchedulerAdapter.accountsContainerScript(engine))
                .contains("graal_migrate", "127.0.0.1", "GRAAL_MIGRATE_PASSWORD", "trap 'exit 0' TERM")
                .doesNotContain("SUPERUSER PASSWORD", "WITH GRANT OPTION", "pg_write_all_data", "*.*");
        if ("postgresql".equals(engine)) {
            assertThat(script).contains("NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS", "GRANT USAGE, CREATE ON SCHEMA public",
                            "SET search_path = pg_catalog, pg_temp", "SET log_min_error_statement = panic", "\\getenv mpass GRAAL_MIGRATE_PASSWORD")
                    // The password never on psql's command line (visible in /proc).
                    .doesNotContain("-v mpass=");
        } else {
            // `_` escaped in the database-level grant; hand grants revoked first.
            assertThat(script).contains("//_/\\\\_}", "REVOKE ALL PRIVILEGES, GRANT OPTION FROM");
        }
        // Every password by secretKeyRef: the superuser's from the database Secret, the migration one from its own Secret.
        List<Map<String, Object>> env = (List<Map<String, Object>>) accounts.get("env");
        assertThat(env).filteredOn(e -> String.valueOf(e.get("name")).contains("PASSWORD"))
                .allSatisfy(e -> assertThat(e).doesNotContainKey("value").containsKey("valueFrom"))
                .extracting(e -> ((Map<String, Object>) ((Map<String, Object>) e.get("valueFrom")).get("secretKeyRef")).get("name"))
                .containsExactly(KubernetesManagedDatabaseSchedulerAdapter.secretName(DW_ID),
                        KubernetesManagedDatabaseSchedulerAdapter.migrationSecretName(DW_ID));
        // Only its own scratch space: neither the data volume, nor TLS, nor the init script.
        assertThat((List<Map<String, Object>>) accounts.get("volumeMounts")).extracting(m -> m.get("name")).containsExactly("accounts-tmp");
        assertThat((List<Map<String, Object>>) pod.get("volumes")).filteredOn(v -> "accounts-tmp".equals(v.get("name"))).singleElement()
                .satisfies(v -> assertThat(v).containsKey("emptyDir"));

        // A database of before the account (TLS on, migration Secret not yet created): no accounts container, no volume.
        Map<String, Object> before = adapter().model(TemplateModels.tenant(), dataWarehouse(engine),
                TemplateModels.instanceTypes().get(TemplateModels.INSTANCE_TYPE), NAMESPACE, 1, true, false);
        Map<String, Object> podBefore = at(load(this.renderer.renderFromTemplateAsString("datawarehouse.statefulset.yaml.ftl", before)),
                "spec", "template", "spec");
        assertThat((List<Map<String, Object>>) podBefore.get("containers")).extracting(c -> c.get("name")).containsExactly("database");
        assertThat((List<Map<String, Object>>) podBefore.get("volumes")).noneSatisfy(v -> assertThat(v.get("name")).isEqualTo("accounts-tmp"));
    }

    @Test
    @DisplayName("sans classe de stockage : aucune clé storageClassName (le gabarit reste neutre ; l'adaptateur exige storage_class en amont)")
    @SuppressWarnings("unchecked")
    void withoutStorageClassTheDefaultOneIsUsed() {
        DataWarehouse dw = dataWarehouse("postgresql");
        ((ExternalDataWarehouseOptions) dw.getOptions()).setStorageClass(null);
        Map<String, Object> model = adapter().modelFor(TemplateModels.tenant(), dw,
                TemplateModels.instanceTypes().get(TemplateModels.INSTANCE_TYPE), NAMESPACE);
        Map<String, Object> sts = load(this.renderer.renderFromTemplateAsString("datawarehouse.statefulset.yaml.ftl", model));
        List<Map<String, Object>> claims = (List<Map<String, Object>>) at(sts, "spec").get("volumeClaimTemplates");
        assertThat(at(claims.get(0), "spec")).doesNotContainKey("storageClassName");
    }

    @ParameterizedTest(name = "{0} : fsGroupChangePolicy OnRootMismatch (un chown récursif casse PGDATA sur Ceph RBD)")
    @ValueSource(strings = {"postgresql", "mysql", "mariadb"})
    void thePodNeverChownsTheVolumeRecursively(String engine) {
        Map<String, Object> sts = load(this.renderer.renderFromTemplateAsString("datawarehouse.statefulset.yaml.ftl", model(engine)));
        Map<String, Object> podSecurity = at(sts, "spec", "template", "spec", "securityContext");
        assertThat(podSecurity).containsEntry("fsGroupChangePolicy", "OnRootMismatch").containsEntry("runAsNonRoot", true);
    }

    @ParameterizedTest(name = "{0} : Service ClusterIP sur le port du moteur")
    @ValueSource(strings = {"postgresql", "mysql", "mariadb"})
    @SuppressWarnings("unchecked")
    void theServiceIsClusterIp(String engine) {
        Map<String, Object> service = load(this.renderer.renderFromTemplateAsString("datawarehouse.service.yaml.ftl", model(engine)));
        assertThat(service.get("kind")).isEqualTo("Service");
        assertThat(at(service, "spec")).doesNotContainKey("externalIPs").doesNotContainKey("loadBalancerIP");
        assertThat(at(service, "spec").get("type")).isIn(null, "ClusterIP");
        List<Map<String, Object>> ports = (List<Map<String, Object>>) at(service, "spec").get("ports");
        assertThat(ports).singleElement().satisfies(p -> assertThat(p).containsEntry("port", "postgresql".equals(engine) ? 5432 : 3306));
    }

    @Test
    @DisplayName("NetworkPolicy : entrée depuis graal-api (namespace de la plateforme) et depuis le namespace, sur le seul port du moteur")
    @SuppressWarnings("unchecked")
    void theNetworkPolicyAdmitsThePlatformAndTheNamespaceOnly() {
        Map<String, Object> policy = load(this.renderer.renderFromTemplateAsString("datawarehouse.network-policy.yaml.ftl", model("postgresql")));
        assertThat(policy.get("kind")).isEqualTo("NetworkPolicy");
        assertThat((List<String>) at(policy, "spec").get("policyTypes")).contains("Ingress");
        List<Map<String, Object>> ingress = (List<Map<String, Object>>) at(policy, "spec").get("ingress");
        assertThat(ingress).singleElement().satisfies(rule -> {
            List<Map<String, Object>> from = (List<Map<String, Object>>) rule.get("from");
            // graal-api, les pods de RUN du locataire (graal-run + tenant_id), les pods du locataire marqués de CET entrepôt
            assertThat(from).hasSize(3);
            assertThat(from.toString()).contains("kubernetes.io/metadata.name=graal").contains("app=graal-api");
            Map<String, Object> runPods = from.stream().filter(f -> f.toString().contains("kubernetes.io/metadata.name=graal-run")).findFirst().orElseThrow();
            assertThat(runPods.toString()).contains("tenant_id=" + TemplateModels.tenant().getId()).doesNotContain("app=graal-api");
            // La règle des runs vise le namespace d'exécution ET le label du locataire : jamais l'un sans l'autre.
            assertThat(runPods).containsKeys("namespaceSelector", "podSelector");
            assertThat(((List<Map<String, Object>>) rule.get("ports"))).singleElement().satisfies(p -> assertThat(p).containsEntry("port", 5432));
        });
    }

    @Test
    @DisplayName("aucun gabarit ne produit de Secret ni de ServiceAccount, aucun ne vise graal-run")
    void noTemplateRendersASecret() {
        for (String template : List.of("datawarehouse.statefulset.yaml.ftl", "datawarehouse.service.yaml.ftl", "datawarehouse.network-policy.yaml.ftl")) {
            Map<String, Object> object = load(this.renderer.renderFromTemplateAsString(template, model("mysql")));
            assertThat(object.get("kind")).isIn("StatefulSet", "Service", "NetworkPolicy");
            assertThat(at(object, "metadata").get("namespace")).isEqualTo(NAMESPACE).isNotEqualTo("graal-run");
        }
    }
}
