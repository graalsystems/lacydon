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
 * Lot L04: at the end of a run, {@code RunEventWatcher} deletes the run's companions — the standalone Flink
 * cluster (JobManager and TaskManagers Deployments, Service) — without waiting for the Job's TTL. By NAME,
 * never by {@code deletecollection} (absent from the Role); the objects of another run remain.
 */
@EnableKubernetesMockClient(crud = true)
class RunCompanionsCleanupTest {

    static KubernetesClient client;

    private void cluster(String run) {
        cluster("tenant-a", run, "");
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
     * K2/K4 security review (2026-11-25, minor 3): the password (or keytab) of a Kerberos identity does not stay
     * an hour in the run's Secret after it ends — the Secret is deleted on the end event, bounded to the tenant.
     */
    @Test
    @DisplayName("end of the run: the run Secret carrying GRAAL_KRB5_PASSWORD or GRAAL_KRB5_KEYTAB is deleted; without a Kerberos key, from another tenant or unknown tenant, kept")
    void theKerberosKeyOfAFinishedRunDoesNotWaitForTheJobTtl() {
        String password = runSecret("tenant-a", "run-a", Map.of(KerberosConnections.PASSWORD_KEY, "c2VjcmV0", "AWS_ACCESS_KEY_ID", "eA=="));
        String keytab = runSecret("tenant-a", "run-k", Map.of(KerberosConnections.KEYTAB_KEY, "BQI="));
        String plain = runSecret("tenant-a", "run-p", Map.of("AWS_ACCESS_KEY_ID", "eA=="));
        String other = runSecret("tenant-b", "run-b", Map.of(KerberosConnections.PASSWORD_KEY, "c2VjcmV0"));

        RunEventWatcher.deleteKerberosCredentials(client, "graal-run", "tenant-a", "job-1", "run-a");
        RunEventWatcher.deleteKerberosCredentials(client, "graal-run", "tenant-a", "job-1", "run-k");
        RunEventWatcher.deleteKerberosCredentials(client, "graal-run", "tenant-a", "job-1", "run-p");
        // run-b's Secret belongs to tenant B: the event of a run of A with the same identifiers does not touch it.
        RunEventWatcher.deleteKerberosCredentials(client, "graal-run", "tenant-a", "job-1", "run-b");
        RunEventWatcher.deleteKerberosCredentials(client, "graal-run", null, "job-1", "run-b");
        // No Secret for this run: nothing, without error.
        RunEventWatcher.deleteKerberosCredentials(client, "graal-run", "tenant-a", "job-1", "run-absent");

        assertThat(exists(password)).as("Kerberos password").isFalse();
        assertThat(exists(keytab)).as("keytab").isFalse();
        assertThat(exists(plain)).as("without a Kerberos key: the Job takes it away at TTL").isTrue();
        assertThat(exists(other)).as("another tenant").isTrue();
    }

    @Test
    @DisplayName("end of the run: the run's Deployments and Service deleted by name, those of another run kept")
    void companionsOfTheFinishedRunAreDeleted() {
        cluster("run-a");
        cluster("run-b");

        RunEventWatcher.deleteRunCompanions(client, "graal-run", "tenant-a", "job-1", "run-a");

        assertThat(client.apps().deployments().inNamespace("graal-run").list().getItems())
                .extracting(d -> d.getMetadata().getName()).containsExactlyInAnyOrder("fjm-run-b", "ftm-run-b");
        assertThat(client.services().inNamespace("graal-run").list().getItems())
                .extracting(s -> s.getMetadata().getName()).containsExactly("fjm-run-b");
    }

    /**
     * Hardening after #928 (2026-11-25): on a global infrastructure, the run namespace is shared. The
     * end-of-run deletions require {@code tenant_id}: an object of ANOTHER tenant with the same {@code job_id} and
     * {@code run_id}, or an object without {@code tenant_id}, remains.
     */
    @Test
    @DisplayName("end of the run: companions and Spark members of another tenant (same job_id/run_id) or without tenant_id kept")
    void anotherTenantsObjectsWithTheSameIdsStay() {
        cluster("tenant-a", "run-a", "");
        cluster("tenant-b", "run-a", "-b");
        client.services().inNamespace("graal-run").resource(new ServiceBuilder()
                .withNewMetadata().withName("without-tenant").withLabels(Map.of("job_id", "job-1", "run_id", "run-a"))
                .endMetadata().build()).create();
        for (String tenant : new String[]{"tenant-a", "tenant-b"}) {
            Map<String, String> member = Map.of("tenant_id", tenant, "job_id", "job-1", "run_id", "run-a",
                    RunEventWatcher.SPARK_MEMBER, "worker");
            client.batch().v1().jobs().inNamespace("graal-run").resource(new JobBuilder()
                    .withNewMetadata().withName("worker-" + tenant).withLabels(member).endMetadata().build()).create();
        }

        RunEventWatcher.deleteRunCompanions(client, "graal-run", "tenant-a", "job-1", "run-a");
        RunEventWatcher.deleteSparkMembers(client, "graal-run", "tenant-a", "job-1", "run-a");
        // Unknown tenant: nothing is deleted.
        RunEventWatcher.deleteRunCompanions(client, "graal-run", null, "job-1", "run-a");
        RunEventWatcher.deleteSparkMembers(client, "graal-run", "", "job-1", "run-a");

        assertThat(client.apps().deployments().inNamespace("graal-run").list().getItems())
                .extracting(d -> d.getMetadata().getName()).containsExactlyInAnyOrder("fjm-run-a-b", "ftm-run-a-b");
        assertThat(client.services().inNamespace("graal-run").list().getItems())
                .extracting(s -> s.getMetadata().getName()).containsExactlyInAnyOrder("fjm-run-a-b", "without-tenant");
        assertThat(client.batch().v1().jobs().inNamespace("graal-run").list().getItems())
                .extracting(j -> j.getMetadata().getName()).containsExactly("worker-tenant-b");
        assertThat(RunEventWatcher.runLabels("t", "j", "r"))
                .containsExactlyInAnyOrderEntriesOf(Map.of("tenant_id", "t", "job_id", "j", "run_id", "r"));
    }
}
