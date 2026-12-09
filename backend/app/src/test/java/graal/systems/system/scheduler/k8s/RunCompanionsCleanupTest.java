package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import io.fabric8.kubernetes.api.model.ServiceBuilder;
import io.fabric8.kubernetes.api.model.apps.DeploymentBuilder;
import io.fabric8.kubernetes.api.model.batch.v1.JobBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.server.mock.EnableKubernetesMockClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Lot L04 : à la fin d'un run, {@code RunEventWatcher} supprime les compagnons du run — le cluster Flink
 * standalone (Deployments JobManager et TaskManagers, Service) — sans attendre le TTL du Job. Par NOM,
 * jamais par {@code deletecollection} (absent du Role) ; les objets d'un autre run restent.
 */
@EnableKubernetesMockClient(crud = true)
class RunCompanionsCleanupTest {

    static KubernetesClient client;

    private void cluster(String run) {
        cluster("locataire-a", run, "");
    }

    private void cluster(String tenant, String run, String suffix) {
        Map<String, String> labels = Map.of("tenant_id", tenant, "job_id", "job-1", "run_id", run, "flink_role", "jobmanager");
        for (String name : new String[]{"fjm-" + run + suffix, "ftm-" + run + suffix}) {
            client.apps().deployments().inNamespace("graal-run").resource(new DeploymentBuilder()
                    .withNewMetadata().withName(name).withLabels(labels).endMetadata().build()).create();
        }
        client.services().inNamespace("graal-run").resource(new ServiceBuilder()
                .withNewMetadata().withName("fjm-" + run + suffix).withLabels(labels).endMetadata().build()).create();
    }

    @AfterEach
    void cleanup() {
        client.apps().deployments().inNamespace("graal-run").delete();
        client.services().inNamespace("graal-run").delete();
        client.batch().v1().jobs().inNamespace("graal-run").delete();
        client.secrets().inNamespace("graal-run").delete();
    }

    private String runSecret(String tenant, String run, Map<String, String> data) {
        String name = KubernetesJobSchedulerAdapter.runCredentialsSecretName(graal.systems.core.Utils.sig40("job-1", run));
        client.secrets().inNamespace("graal-run").resource(new io.fabric8.kubernetes.api.model.SecretBuilder()
                .withNewMetadata().withName(name).withLabels(Map.of("tenant_id", tenant, "job_id", "job-1", "run_id", run)).endMetadata()
                .withData(data).build()).create();
        return name;
    }

    private boolean exists(String name) {
        return client.secrets().inNamespace("graal-run").withName(name).get() != null;
    }

    /**
     * Revue sécurité de K2/K4 (2026-11-25, mineur 3) : le mot de passe (ou la keytab) d'une identité Kerberos ne reste
     * pas une heure dans le Secret du run après sa fin — le Secret est supprimé à l'événement de fin, borné au locataire.
     */
    @Test
    @DisplayName("fin du run : le Secret du run qui porte GRAAL_KRB5_PASSWORD ou GRAAL_KRB5_KEYTAB est supprimé ; sans clé Kerberos, d'un autre locataire ou locataire inconnu, gardé")
    void theKerberosKeyOfAFinishedRunDoesNotWaitForTheJobTtl() {
        String password = runSecret("locataire-a", "run-a", Map.of(KerberosConnections.PASSWORD_KEY, "c2VjcmV0", "AWS_ACCESS_KEY_ID", "eA=="));
        String keytab = runSecret("locataire-a", "run-k", Map.of(KerberosConnections.KEYTAB_KEY, "BQI="));
        String plain = runSecret("locataire-a", "run-p", Map.of("AWS_ACCESS_KEY_ID", "eA=="));
        String other = runSecret("locataire-b", "run-b", Map.of(KerberosConnections.PASSWORD_KEY, "c2VjcmV0"));

        RunEventWatcher.deleteKerberosCredentials(client, "graal-run", "locataire-a", "job-1", "run-a");
        RunEventWatcher.deleteKerberosCredentials(client, "graal-run", "locataire-a", "job-1", "run-k");
        RunEventWatcher.deleteKerberosCredentials(client, "graal-run", "locataire-a", "job-1", "run-p");
        // Le Secret de run-b est celui du locataire B : l'événement d'un run de A aux mêmes identifiants n'y touche pas.
        RunEventWatcher.deleteKerberosCredentials(client, "graal-run", "locataire-a", "job-1", "run-b");
        RunEventWatcher.deleteKerberosCredentials(client, "graal-run", null, "job-1", "run-b");
        // Aucun Secret pour ce run : rien, sans erreur.
        RunEventWatcher.deleteKerberosCredentials(client, "graal-run", "locataire-a", "job-1", "run-absent");

        assertThat(exists(password)).as("mot de passe Kerberos").isFalse();
        assertThat(exists(keytab)).as("keytab").isFalse();
        assertThat(exists(plain)).as("sans clé Kerberos : le Job l'emporte au TTL").isTrue();
        assertThat(exists(other)).as("autre locataire").isTrue();
    }

    @Test
    @DisplayName("fin du run : Deployments et Service du run supprimés par nom, ceux d'un autre run gardés")
    void companionsOfTheFinishedRunAreDeleted() {
        cluster("run-a");
        cluster("run-b");

        RunEventWatcher.deleteRunCompanions(client, "graal-run", "locataire-a", "job-1", "run-a");

        assertThat(client.apps().deployments().inNamespace("graal-run").list().getItems())
                .extracting(d -> d.getMetadata().getName()).containsExactlyInAnyOrder("fjm-run-b", "ftm-run-b");
        assertThat(client.services().inNamespace("graal-run").list().getItems())
                .extracting(s -> s.getMetadata().getName()).containsExactly("fjm-run-b");
    }

    /**
     * Durcissement après #928 (2026-11-25) : sur une infrastructure globale, le namespace des runs est partagé. Les
     * suppressions de fin de run exigent {@code tenant_id} : un objet d'un AUTRE locataire aux mêmes {@code job_id} et
     * {@code run_id}, ou un objet sans {@code tenant_id}, reste.
     */
    @Test
    @DisplayName("fin du run : compagnons et membres Spark d'un autre locataire (mêmes job_id/run_id) ou sans tenant_id gardés")
    void anotherTenantsObjectsWithTheSameIdsStay() {
        cluster("locataire-a", "run-a", "");
        cluster("locataire-b", "run-a", "-b");
        client.services().inNamespace("graal-run").resource(new ServiceBuilder()
                .withNewMetadata().withName("sans-locataire").withLabels(Map.of("job_id", "job-1", "run_id", "run-a"))
                .endMetadata().build()).create();
        for (String tenant : new String[]{"locataire-a", "locataire-b"}) {
            Map<String, String> member = Map.of("tenant_id", tenant, "job_id", "job-1", "run_id", "run-a",
                    RunEventWatcher.SPARK_MEMBER, "worker");
            client.batch().v1().jobs().inNamespace("graal-run").resource(new JobBuilder()
                    .withNewMetadata().withName("worker-" + tenant).withLabels(member).endMetadata().build()).create();
        }

        RunEventWatcher.deleteRunCompanions(client, "graal-run", "locataire-a", "job-1", "run-a");
        RunEventWatcher.deleteSparkMembers(client, "graal-run", "locataire-a", "job-1", "run-a");
        // Locataire inconnu : rien n'est supprimé.
        RunEventWatcher.deleteRunCompanions(client, "graal-run", null, "job-1", "run-a");
        RunEventWatcher.deleteSparkMembers(client, "graal-run", "", "job-1", "run-a");

        assertThat(client.apps().deployments().inNamespace("graal-run").list().getItems())
                .extracting(d -> d.getMetadata().getName()).containsExactlyInAnyOrder("fjm-run-a-b", "ftm-run-a-b");
        assertThat(client.services().inNamespace("graal-run").list().getItems())
                .extracting(s -> s.getMetadata().getName()).containsExactlyInAnyOrder("fjm-run-a-b", "sans-locataire");
        assertThat(client.batch().v1().jobs().inNamespace("graal-run").list().getItems())
                .extracting(j -> j.getMetadata().getName()).containsExactly("worker-locataire-b");
        assertThat(RunEventWatcher.runLabels("t", "j", "r"))
                .containsExactlyInAnyOrderEntriesOf(Map.of("tenant_id", "t", "job_id", "j", "run_id", "r"));
    }
}
