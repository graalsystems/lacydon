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
import graal.systems.system.SparkOptions;
import io.fabric8.kubernetes.api.model.HasMetadata;
import io.fabric8.kubernetes.api.model.apps.Deployment;
import io.fabric8.kubernetes.api.model.batch.v1.Job;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.server.mock.KubernetesCrudDispatcher;
import io.fabric8.kubernetes.client.server.mock.KubernetesMockServer;
import io.fabric8.mockwebserver.Context;
import io.fabric8.mockwebserver.MockWebServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ADR 0114, lot K1, seconde partie — revue sécurité du 2026-11-23, n° 1 : les membres d'un run kerbérisé (workers de Spark
 * réparti, JobManager et TaskManagers de Flink) naissent RETENUS (Job suspendu, Deployment à 0 réplique) et ne partent
 * qu'au démarrage du conteneur du driver, après son kinit : une keytab au mauvais kvno ne fait qu'une demande au KDC.
 * Le master Spark, qui ne parle pas Kerberos, n'est ni retenu ni porteur d'un ticket. Sans ticket : rien ne change.
 */
class KerberosMemberGateTest {

    private static final String NS = "graal-run";
    /** Le locataire des modèles de {@link TemplateModels} (label {@code tenant_id} des membres). */
    private static final String TENANT = "energie-demo";

    private final KubernetesMockServer server = new KubernetesMockServer(new Context(), new MockWebServer(), new HashMap<>(),
            new KubernetesCrudDispatcher(), false);
    private final FreemarkerRenderer renderer = new FreemarkerRenderer(Optional.empty());
    private KubernetesClient client;

    @BeforeEach
    void start() {
        this.server.init();
        this.client = this.server.createClient();
    }

    @AfterEach
    void stop() {
        this.client.close();
        this.server.destroy();
    }

    private void create(String template, Map<String, Object> root) {
        String yaml = this.renderer.renderFromTemplateAsString(template, root);
        for (HasMetadata o : this.client.load(new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8))).items()) {
            o.getMetadata().setNamespace(NS);
            this.client.resource(o).inNamespace(NS).create();
        }
    }

    private Map<String, Object> sparkRoot(boolean kerberos) {
        SparkOptions spark = (SparkOptions) TemplateModels.options("spark");
        spark.setNumberExecutors(2);
        Map<String, Object> root = TemplateModels.prepared(TemplateModels.job(spark));
        return kerberos ? GoldenTemplatesTest.kerberos(root) : root;
    }

    private Map<String, Object> flinkRoot(boolean kerberos) {
        Map<String, Object> root = TemplateTypes.withJobType(TemplateModels.prepared(TemplateModels.job(TemplateModels.options("flink-standalone"))));
        return kerberos ? GoldenTemplatesTest.kerberos(root) : root;
    }

    private Job job(String suffix) {
        return this.client.batch().v1().jobs().inNamespace(NS).list().getItems().stream()
                .filter(j -> j.getMetadata().getName().endsWith(suffix)).findFirst().orElseThrow();
    }

    private List<Deployment> deployments() {
        return this.client.apps().deployments().inNamespace(NS).list().getItems();
    }

    @Test
    @DisplayName("Spark réparti kerbérisé : workers suspendus jusqu'au driver, master sans ticket ni retenue ; repris une fois")
    void sparkWorkersWaitForTheDriversTicket() {
        Map<String, Object> root = sparkRoot(true);
        create("spark.distributed.yaml.ftl", root);
        Job worker = job("-worker");
        Job master = job("-master");
        assertThat(worker.getSpec().getSuspend()).isTrue();
        assertThat(worker.getMetadata().getLabels()).containsEntry(RunEventWatcher.KERBEROS_GATE, "driver");
        assertThat(master.getSpec().getSuspend()).as("le master ne parle pas Kerberos : il part tout de suite").isNotEqualTo(Boolean.TRUE);
        assertThat(master.getSpec().getTemplate().getSpec().getInitContainers()).isEmpty();
        assertThat(String.valueOf(master.getSpec().getTemplate().getSpec().getContainers().getFirst().getEnv())).doesNotContain("KRB5");
        assertThat(worker.getSpec().getTemplate().getSpec().getTerminationGracePeriodSeconds()).isEqualTo(60L);

        String jobId = worker.getMetadata().getLabels().get("job_id");
        String runId = worker.getMetadata().getLabels().get("run_id");
        RunEventWatcher.releaseKerberosGate(this.client, NS, TENANT, jobId, runId);
        assertThat(job("-worker").getSpec().getSuspend()).isFalse();
        // Idempotent : un second démarrage du driver (événement rejoué) ne touche plus rien.
        RunEventWatcher.releaseKerberosGate(this.client, NS, TENANT, jobId, runId);
        assertThat(job("-worker").getSpec().getSuspend()).isFalse();
        // Un AUTRE run (même job) n'est jamais repris par erreur.
        assertThat(job("-master").getMetadata().getLabels()).doesNotContainKey(RunEventWatcher.KERBEROS_GATE);
    }

    @Test
    @DisplayName("Flink standalone kerbérisé : JobManager et TaskManagers à 0 réplique jusqu'au driver, puis à leur taille")
    void flinkMembersWaitForTheDriversTicket() {
        Map<String, Object> root = flinkRoot(true);
        create("flink.jobmanager.deployment.yaml.ftl", root);
        create("flink.taskmanager.deployment.yaml.ftl", root);
        assertThat(deployments()).hasSize(2).allSatisfy(d -> {
            assertThat(d.getSpec().getReplicas()).isZero();
            assertThat(d.getMetadata().getLabels()).containsEntry(RunEventWatcher.KERBEROS_GATE, "driver");
        });
        Deployment tm = deployments().stream().filter(d -> d.getMetadata().getName().startsWith("ftm-")).findFirst().orElseThrow();
        String wanted = tm.getMetadata().getAnnotations().get(RunEventWatcher.GATED_REPLICAS);
        RunEventWatcher.releaseKerberosGate(this.client, NS, TENANT, tm.getMetadata().getLabels().get("job_id"), tm.getMetadata().getLabels().get("run_id"));
        assertThat(deployments()).allSatisfy(d -> assertThat(d.getSpec().getReplicas())
                .isEqualTo(Integer.parseInt(d.getMetadata().getAnnotations().get(RunEventWatcher.GATED_REPLICAS))));
        assertThat(Integer.parseInt(wanted)).isEqualTo(((Map<?, ?>) ((Map<?, ?>) root.get(RunFlinkCluster.MODEL)).get("taskManager")).get("replicas"));
    }

    private static io.fabric8.kubernetes.api.model.Pod podWithKinit(io.fabric8.kubernetes.api.model.ContainerState state) {
        return new io.fabric8.kubernetes.api.model.PodBuilder().withNewMetadata().withName("fjm-x").withCreationTimestamp("2026-11-23T03:00:00Z").endMetadata()
                .withNewStatus().addNewInitContainerStatus().withName("kinit").withState(state)
                .withNewLastState().withNewTerminated().withExitCode(3)
                .withMessage("KERBEROS_KEY_MISMATCH: kinit: Preauthentication failed while getting initial credentials").endTerminated().endLastState()
                .endInitContainerStatus().endStatus().build();
    }

    @Test
    @DisplayName("revue n° 5 : l'échec précédent d'un kinit de Deployment n'est la cause que s'il ATTEND sa relance")
    void aPreviousKinitFailureCountsOnlyWhileWaitingForARestart() {
        var waiting = new io.fabric8.kubernetes.api.model.ContainerStateBuilder().withNewWaiting().withReason("CrashLoopBackOff").endWaiting().build();
        var running = new io.fabric8.kubernetes.api.model.ContainerStateBuilder().withNewRunning().endRunning().build();
        var done = new io.fabric8.kubernetes.api.model.ContainerStateBuilder().withNewTerminated().withExitCode(0).endTerminated().build();
        assertThat(KerberosRunFailures.of(List.of(podWithKinit(waiting)))).hasValueSatisfying(f -> assertThat(f.code()).isEqualTo("KERBEROS_KEY_MISMATCH"));
        assertThat(KerberosRunFailures.of(List.of(podWithKinit(running)))).as("kinit qui réessaie : pas (encore) de cause").isEmpty();
        assertThat(KerberosRunFailures.of(List.of(podWithKinit(done)))).as("kinit qui a fini par réussir").isEmpty();
    }

    @Test
    @DisplayName("contre-revue n° 2 : un kinit de Deployment en échec définitif arrête le cluster Flink (0 réplique) ; un KDC injoignable non")
    void aDefinitiveKinitFailureOfAFlinkMemberStopsTheCluster() {
        Map<String, Object> root = flinkRoot(true);
        create("flink.jobmanager.deployment.yaml.ftl", root);
        create("flink.taskmanager.deployment.yaml.ftl", root);
        Deployment tm = deployments().stream().filter(d -> d.getMetadata().getName().startsWith("ftm-")).findFirst().orElseThrow();
        String jobId = tm.getMetadata().getLabels().get("job_id");
        String runId = tm.getMetadata().getLabels().get("run_id");
        RunEventWatcher.releaseKerberosGate(this.client, NS, TENANT, jobId, runId);
        assertThat(deployments()).allSatisfy(d -> assertThat(d.getSpec().getReplicas()).isPositive());

        var waiting = new io.fabric8.kubernetes.api.model.ContainerStateBuilder().withNewWaiting().withReason("CrashLoopBackOff").endWaiting().build();
        assertThat(RunEventWatcher.definitiveKinitFailure(podWithKinit(waiting)))
                .hasValueSatisfying(f -> assertThat(f.code()).isEqualTo("KERBEROS_KEY_MISMATCH"));
        io.fabric8.kubernetes.api.model.Pod unreachable = podWithKinit(waiting);
        unreachable.getStatus().getInitContainerStatuses().getFirst().getLastState().getTerminated()
                .setMessage("KERBEROS_KDC_UNREACHABLE: kinit: Cannot contact any KDC for realm 'ACME.GRAAL' while getting initial credentials");
        assertThat(RunEventWatcher.definitiveKinitFailure(unreachable)).as("un KDC injoignable peut revenir").isEmpty();

        RunEventWatcher.stopFlinkCluster(this.client, NS, TENANT, jobId, runId);
        assertThat(deployments()).hasSize(2).allSatisfy(d -> assertThat(d.getSpec().getReplicas()).isZero());
    }

    @Test
    @DisplayName("sans ticket : membres créés prêts à partir, aucune retenue")
    void withoutKerberosNothingIsHeld() {
        create("spark.distributed.yaml.ftl", sparkRoot(false));
        create("flink.jobmanager.deployment.yaml.ftl", flinkRoot(false));
        create("flink.taskmanager.deployment.yaml.ftl", flinkRoot(false));
        assertThat(job("-worker").getSpec().getSuspend()).isNotEqualTo(Boolean.TRUE);
        assertThat(deployments()).allSatisfy(d -> {
            assertThat(d.getSpec().getReplicas()).isPositive();
            assertThat(d.getMetadata().getLabels()).doesNotContainKey(RunEventWatcher.KERBEROS_GATE);
        });
    }

    /**
     * 2026-11-25 (après #931) : la reprise des membres retenus et l'arrêt d'un cluster Flink ne visent que les objets du
     * LOCATAIRE du run. Le namespace des runs d'une infrastructure globale est partagé : mêmes job_id et run_id chez un
     * autre locataire (ou un locataire inconnu) ne touchent rien.
     */
    @Test
    @DisplayName("tenant_id dans le sélecteur : un autre locataire, ou aucun, ne reprend ni n'arrête les membres du run")
    void gateAndFlinkStopAreScopedToTheTenant() {
        Map<String, Object> root = flinkRoot(true);
        create("flink.jobmanager.deployment.yaml.ftl", root);
        create("flink.taskmanager.deployment.yaml.ftl", root);
        Deployment tm = deployments().stream().filter(d -> d.getMetadata().getName().startsWith("ftm-")).findFirst().orElseThrow();
        assertThat(tm.getMetadata().getLabels()).containsEntry("tenant_id", TENANT);
        String jobId = tm.getMetadata().getLabels().get("job_id");
        String runId = tm.getMetadata().getLabels().get("run_id");

        RunEventWatcher.releaseKerberosGate(this.client, NS, "autre-locataire", jobId, runId);
        RunEventWatcher.releaseKerberosGate(this.client, NS, null, jobId, runId);
        assertThat(deployments()).as("retenus : le sélecteur d'un autre locataire ne les voit pas")
                .allSatisfy(d -> assertThat(d.getSpec().getReplicas()).isZero());

        RunEventWatcher.releaseKerberosGate(this.client, NS, TENANT, jobId, runId);
        assertThat(deployments()).allSatisfy(d -> assertThat(d.getSpec().getReplicas()).isPositive());

        RunEventWatcher.stopFlinkCluster(this.client, NS, "autre-locataire", jobId, runId);
        RunEventWatcher.stopFlinkCluster(this.client, NS, " ", jobId, runId);
        assertThat(deployments()).as("un autre locataire n'arrête pas ce cluster")
                .allSatisfy(d -> assertThat(d.getSpec().getReplicas()).isPositive());
        RunEventWatcher.stopFlinkCluster(this.client, NS, TENANT, jobId, runId);
        assertThat(deployments()).allSatisfy(d -> assertThat(d.getSpec().getReplicas()).isZero());
    }
}
