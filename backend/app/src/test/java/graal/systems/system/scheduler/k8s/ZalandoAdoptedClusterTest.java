// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.scheduler.k8s;

import static org.assertj.core.api.Assertions.assertThat;

import graal.systems.system.AdoptOptions;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.Secret;
import io.fabric8.kubernetes.api.model.networking.v1.NetworkPolicy;
import io.fabric8.kubernetes.api.model.networking.v1.NetworkPolicyPeer;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** Le CR, les Secrets et les refus de l'adoption d'un cluster Zalando (ADR 0119), sans cluster. */
class ZalandoAdoptedClusterTest {

    private static AdoptOptions valid() {
        AdoptOptions adopt = new AdoptOptions();
        adopt.setCredentialsSecretId("sec-1");
        adopt.setS3WalPath("s3://bucket-wal/spilo/source-pg/wal/17");
        adopt.setS3Endpoint("http://10.0.0.10:7480");
        adopt.setS3Region("fr-par");
        adopt.setSourceVersion("17");
        return adopt;
    }

    @Test
    void aWellFormedAdoptionIsAccepted() {
        assertThat(ZalandoAdoptedCluster.refusal(valid())).isNull();
    }

    @Test
    void malformedOptionsAreRefusedBeforeAnyObject() {
        assertThat(ZalandoAdoptedCluster.refusal(null)).isNotNull();
        AdoptOptions noSecret = valid();
        noSecret.setCredentialsSecretId(" ");
        assertThat(ZalandoAdoptedCluster.refusal(noSecret)).contains("credentials_secret_id");
        AdoptOptions badPath = valid();
        badPath.setS3WalPath("https://bucket/x");
        assertThat(ZalandoAdoptedCluster.refusal(badPath)).contains("s3_wal_path");
        AdoptOptions badEndpoint = valid();
        badEndpoint.setS3Endpoint("ftp://host");
        assertThat(ZalandoAdoptedCluster.refusal(badEndpoint)).contains("s3_endpoint");
        AdoptOptions userInfo = valid();
        userInfo.setS3Endpoint("https://user:pass@host");
        assertThat(ZalandoAdoptedCluster.refusal(userInfo)).contains("s3_endpoint");
        AdoptOptions badVersion = valid();
        badVersion.setSourceVersion("17; drop");
        assertThat(ZalandoAdoptedCluster.refusal(badVersion)).contains("source_version");
    }

    @Test
    @SuppressWarnings("unchecked")
    void theClusterIsAStandbyOfTheArchiveAndCarriesNoSecretValue() {
        Map<String, Object> cr = ZalandoAdoptedCluster.clusterSpec("dw-abc", "graal-c360", Map.of("a", "b"), valid(), "1", 2048,
                "10Gi", "csi-rbd-sc");
        Map<String, Object> spec = (Map<String, Object>) cr.get("spec");
        assertThat((Map<String, Object>) spec.get("standby")).containsEntry("s3_wal_path", "s3://bucket-wal/spilo/source-pg/wal/17");
        assertThat(spec).doesNotContainKey("clone");
        assertThat((Map<String, Object>) spec.get("volume")).containsEntry("storageClass", "csi-rbd-sc");
        assertThat(spec.get("teamId")).isEqualTo("dw");
        assertThat(cr.toString()).doesNotContain("password");
        assertThat(spec).doesNotContainKey("dockerImage");
    }

    @Test
    @SuppressWarnings("unchecked")
    void theStandbyCarriesTheSettingsOfTheSourceItMustMatch() {
        AdoptOptions adopt = valid();
        adopt.setParameters(Map.of("max_connections", " 300 ", "max_worker_processes", "8"));
        assertThat(ZalandoAdoptedCluster.refusal(adopt)).isNull();
        Map<String, Object> cr = ZalandoAdoptedCluster.clusterSpec("dw-abc", "graal-c360", Map.of(), adopt, "1", 2048, "10Gi", "csi-rbd-sc");
        Map<String, Object> postgresql = (Map<String, Object>) ((Map<String, Object>) cr.get("spec")).get("postgresql");
        assertThat(postgresql).containsEntry("version", "17");
        assertThat((Map<String, String>) postgresql.get("parameters"))
                .containsExactlyInAnyOrderEntriesOf(Map.of("max_connections", "300", "max_worker_processes", "8"));
        Map<String, Object> without = ZalandoAdoptedCluster.clusterSpec("dw-abc", "graal-c360", Map.of(), valid(), "1", 2048, "10Gi", "csi-rbd-sc");
        assertThat((Map<String, Object>) ((Map<String, Object>) without.get("spec")).get("postgresql")).doesNotContainKey("parameters");
    }

    @Test
    void onlyTheClosedListOfIntegerSettingsIsAccepted() {
        AdoptOptions other = valid();
        other.setParameters(Map.of("archive_command", "curl evil"));
        assertThat(ZalandoAdoptedCluster.refusal(other)).contains("adopt.parameters");
        AdoptOptions notInteger = valid();
        notInteger.setParameters(Map.of("max_connections", "300; x"));
        assertThat(ZalandoAdoptedCluster.refusal(notInteger)).contains("max_connections");
    }

    @Test
    @SuppressWarnings("unchecked")
    void theSpiloImageOfTheSourceIsPinnedWhenConfigured() {
        Map<String, Object> cr = ZalandoAdoptedCluster.clusterSpec("dw-abc", "graal-c360", Map.of(), valid(), "1", 2048,
                "10Gi", "csi-rbd-sc", " harbor.example/ghcr-proxy/zalando/spilo-17:4.0-p2 ");
        assertThat((Map<String, Object>) cr.get("spec")).containsEntry("dockerImage", "harbor.example/ghcr-proxy/zalando/spilo-17:4.0-p2");
    }

    @Test
    void theSecretsAreNamedForTheOperatorAndHoldTheCredentials() {
        List<Secret> secrets = ZalandoAdoptedCluster.secrets("dw-abc", "graal-c360", Map.of(), Map.of(
                ZalandoAdoptedCluster.S3_ACCESS_KEY, "ak", ZalandoAdoptedCluster.S3_SECRET_KEY, "sk",
                ZalandoAdoptedCluster.POSTGRES_PASSWORD, "pp", ZalandoAdoptedCluster.STANDBY_PASSWORD, "sp"));
        assertThat(secrets).extracting(s -> s.getMetadata().getName()).containsExactlyInAnyOrder(
                "dw-abc-s3",
                "postgres.dw-abc.credentials.postgresql.acid.zalan.do",
                "standby.dw-abc.credentials.postgresql.acid.zalan.do");
    }

    @Test
    void statusFollowsTheOperatorPhase() {
        assertThat(ZalandoAdoptedCluster.status(null)).isEqualTo("unknown");
        assertThat(ZalandoAdoptedCluster.status(cr(2, "Running"))).isEqualTo("running");
        assertThat(ZalandoAdoptedCluster.status(cr(2, "Creating"))).isEqualTo("starting");
        assertThat(ZalandoAdoptedCluster.status(cr(2, "SyncFailed"))).isEqualTo("failed");
        assertThat(ZalandoAdoptedCluster.status(cr(0, "Running"))).isEqualTo("stopped");
    }

    private static GenericKubernetesResource cr(int instances, String phase) {
        GenericKubernetesResource cr = new GenericKubernetesResource();
        cr.setAdditionalProperty("spec", Map.of("numberOfInstances", instances));
        cr.setAdditionalProperty("status", Map.of("PostgresClusterStatus", phase));
        return cr;
    }

    private static AdoptOptions withClients(String... namespaces) {
        AdoptOptions adopt = valid();
        adopt.setClientNamespaces(List.of(namespaces));
        return adopt;
    }

    @Test
    void clientNamespacesAreValidatedBeforeAnyObject() {
        assertThat(ZalandoAdoptedCluster.refusal(withClients("insights360", "bi-1"), "graal", "graal-run")).isNull();
        assertThat(ZalandoAdoptedCluster.refusal(withClients("a", "b", "c", "d", "e", "f"))).contains("at most 5");
        assertThat(ZalandoAdoptedCluster.refusal(withClients("Insights"))).contains("DNS-1123");
        assertThat(ZalandoAdoptedCluster.refusal(withClients("-x"))).contains("DNS-1123");
        assertThat(ZalandoAdoptedCluster.refusal(withClients("a".repeat(64)))).contains("DNS-1123");
        assertThat(ZalandoAdoptedCluster.refusal(withClients(""))).contains("DNS-1123");
        for (String forbidden : List.of("kube-system", "kube-public", "kube-node-lease", "default", "kube-anything")) {
            assertThat(ZalandoAdoptedCluster.refusal(withClients(forbidden))).as(forbidden).contains("system namespace");
        }
        assertThat(ZalandoAdoptedCluster.refusal(withClients("graal"), "graal", "graal-run")).contains("platform");
        assertThat(ZalandoAdoptedCluster.refusal(withClients("graal-run"), "graal", "graal-run")).contains("run namespace");
        assertThat(ZalandoAdoptedCluster.refusal(withClients("a", "a"))).contains("twice");
        AdoptOptions withNull = valid();
        withNull.setClientNamespaces(java.util.Arrays.asList("a", null));
        assertThat(ZalandoAdoptedCluster.refusal(withNull)).contains("DNS-1123");
    }

    @Test
    void eachClientNamespaceGetsOneWholeNamespacePeerOnTheDatabasePortOnly() {
        graal.systems.core.Tenant tenant = graal.systems.system.scheduler.k8s.TemplateModels.tenant();
        NetworkPolicy without = ZalandoAdoptedCluster.networkPolicy("dw-abc", "graal-c360", Map.of(), tenant, "graal", Map.of("app", "graal-api"),
                "graal-run", "postgres-operator");
        NetworkPolicy with = ZalandoAdoptedCluster.networkPolicy("dw-abc", "graal-c360", Map.of(), tenant, "graal", Map.of("app", "graal-api"),
                "graal-run", "postgres-operator", List.of("insights360", "bi-1"));
        List<NetworkPolicyPeer> before = without.getSpec().getIngress().get(0).getFrom();
        List<NetworkPolicyPeer> after = with.getSpec().getIngress().get(0).getFrom();
        assertThat(after).hasSize(before.size() + 2);
        assertThat(after.subList(before.size(), after.size())).allSatisfy(peer -> assertThat(peer.getPodSelector()).isNull())
                .extracting(peer -> peer.getNamespaceSelector().getMatchLabels().get("kubernetes.io/metadata.name"))
                .containsExactly("insights360", "bi-1");
        assertThat(with.getSpec().getIngress().get(0).getPorts()).extracting(p -> p.getPort().getIntVal()).containsExactly(5432);
        // la règle des membres (5432 + 8008) ne change pas : jamais 8008 pour un client
        assertThat(with.getSpec().getIngress().get(1)).isEqualTo(without.getSpec().getIngress().get(1));
        assertThat(with.getSpec().getIngress()).hasSize(2);
    }

    @Test
    void theBackupSecretCanOnlyBeTheClustersOwn() {
        assertThat(ZalandoAdoptedCluster.backupSecretRefusal("dw-abc", null)).isNull();
        assertThat(ZalandoAdoptedCluster.backupSecretRefusal("dw-abc", "dw-abc-walg-prod")).isNull();
        assertThat(ZalandoAdoptedCluster.backupSecretRefusal("dw-abc", "dw-other-walg-prod")).contains("dw-abc-walg-");
        assertThat(ZalandoAdoptedCluster.backupSecretRefusal("dw-abc", "dw-abc-walg-")).contains("dw-abc-walg-");
        assertThat(ZalandoAdoptedCluster.backupSecretRefusal("dw-abc", "dw-abc-walg-Prod")).contains("dw-abc-walg-");
        assertThat(ZalandoAdoptedCluster.backupSecretRefusal("dw-abc", "graal-app-secrets")).contains("dw-abc-walg-");
    }

    @Test
    @SuppressWarnings("unchecked")
    void theBackupIdentityIsThreeSecretRefsAndSurvivesThePromotion() {
        AdoptOptions adopt = valid();
        adopt.setBackupSecret("dw-abc-walg-prod");
        Map<String, Object> spec = (Map<String, Object>) ZalandoAdoptedCluster.clusterSpec("dw-abc", "ns", Map.of(), adopt, "1", 1024, "10Gi", "fast")
                .get("spec");
        List<Map<String, Object>> env = (List<Map<String, Object>>) spec.get("env");
        for (String key : ZalandoAdoptedCluster.BACKUP_KEYS) {
            assertThat(env).anySatisfy(e -> {
                assertThat(e.get("name")).isEqualTo(key);
                assertThat(((Map<String, Object>) ((Map<String, Object>) e.get("valueFrom")).get("secretKeyRef")))
                        .containsEntry("name", "dw-abc-walg-prod").containsEntry("key", key);
            });
        }
        assertThat(env).noneSatisfy(e -> assertThat(e).containsKey("value").containsEntry("name", "AWS_SECRET_ACCESS_KEY"));
        assertThat(ZalandoAdoptedCluster.backupEnv(null)).isEmpty();
        assertThat(ZalandoAdoptedCluster.backupEnv(" ")).isEmpty();
    }

    @Test
    @SuppressWarnings("unchecked")
    void theMajorComesFromTheSourceThenTheOperatorSetting() {
        AdoptOptions adopt = valid();
        adopt.setSourceVersion(null);
        // L'archive ne dit pas sa majeure : l'exploitant décide (18 par défaut, réglable)
        adopt.setS3WalPath("s3://bucket-wal/archive");
        assertThat(ZalandoAdoptedCluster.versionOf(adopt)).isEqualTo("18");
        assertThat(ZalandoAdoptedCluster.versionOf(adopt, "19")).isEqualTo("19");
        assertThat(ZalandoAdoptedCluster.versionOf(adopt, " ")).isEqualTo("18");
        Map<String, Object> spec = (Map<String, Object>) ZalandoAdoptedCluster
                .clusterSpec("dw-abc", "ns", Map.of(), adopt, "1", 1024, "10Gi", "fast", null, "19").get("spec");
        assertThat(((Map<String, Object>) spec.get("postgresql")).get("version")).isEqualTo("19");
        adopt.setSourceVersion("16");
        assertThat(ZalandoAdoptedCluster.versionOf(adopt, "18")).isEqualTo("16");
    }

    @Test
    @DisplayName("la majeure d'un cluster adopté : source_version, sinon l'archive (.../wal/17), sinon le défaut 18 ; deux majeures contradictoires refusées")
    void theMajorFollowsTheSourceBeforeTheDefault() {
        AdoptOptions given = valid();
        given.setSourceVersion("16");
        given.setS3WalPath("s3://bucket-wal/spilo/source-pg/wal/16");
        assertThat(ZalandoAdoptedCluster.versionOf(given, "18")).isEqualTo("16");
        // pas de source_version : celle que porte le chemin d'archive de Spilo, jamais le défaut
        AdoptOptions fromPath = valid();
        fromPath.setSourceVersion(null);
        assertThat(ZalandoAdoptedCluster.versionOf(fromPath, "18")).isEqualTo("17");
        assertThat(ZalandoAdoptedCluster.versionOf(fromPath, "18")).isEqualTo("17");
        // ni l'un ni l'autre : le défaut, PostgreSQL 18
        AdoptOptions neither = valid();
        neither.setSourceVersion(null);
        neither.setS3WalPath("s3://bucket-wal/some/prefix");
        assertThat(ZalandoAdoptedCluster.versionOf(neither, "18")).isEqualTo("18");
        assertThat(ZalandoAdoptedCluster.versionOf(neither)).isEqualTo("18");
        assertThat(ZalandoAdoptedCluster.versionOf(neither, " ")).isEqualTo("18");
        // le CR suit la même règle
        @SuppressWarnings("unchecked")
        Map<String, Object> postgresql = (Map<String, Object>) ((Map<String, Object>) ZalandoAdoptedCluster
                .clusterSpec("dw-abc", "ns", Map.of(), fromPath, "1", 2048, "10Gi", "csi-rbd-sc", null, "18").get("spec")).get("postgresql");
        assertThat(postgresql).containsEntry("version", "17");
        // contradiction : un standby de 18 sur une archive de 17 ne démarrerait jamais
        AdoptOptions contradictory = valid();
        contradictory.setSourceVersion("18");
        assertThat(ZalandoAdoptedCluster.refusal(contradictory)).contains("source_version", "17");
        assertThat(ZalandoAdoptedCluster.refusal(valid())).isNull();
    }
}
