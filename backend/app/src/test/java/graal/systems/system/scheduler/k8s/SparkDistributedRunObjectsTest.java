package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.common.FreemarkerRenderer;
import graal.systems.system.Job;
import graal.systems.system.SparkOptions;
import io.fabric8.kubernetes.api.model.Container;
import io.fabric8.kubernetes.api.model.EnvVar;
import io.fabric8.kubernetes.api.model.ObjectMetaBuilder;
import io.fabric8.kubernetes.api.model.OwnerReference;
import io.fabric8.kubernetes.api.model.PodSpec;
import io.fabric8.kubernetes.api.model.Service;
import io.fabric8.kubernetes.api.model.batch.v1.JobBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.server.mock.KubernetesMockServer;
import io.fabric8.kubernetes.client.utils.Serialization;
import io.fabric8.mockwebserver.http.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * DISTRIBUTED Spark (registry F4.1, ADR 0018 and 0036): a run with {@code numberExecutors} ≥ 2 creates, after
 * the driver's Job, ONE Service without IP and TWO Jobs (the master, the indexed workers), all owned by
 * the driver's Job. Nothing else: no Secret, no ServiceAccount, no RoleBinding, no CRD — the mock
 * apiserver only accepts Services and Jobs. The pods follow PSA restricted, mount no token,
 * and read from the run's Secret only the {@code spark.authenticate} key.
 */
class SparkDistributedRunObjectsTest {

    private static final String NAMESPACE = "graal-run";

    private final KubernetesMockServer server = new KubernetesMockServer(false);
    private final FreemarkerRenderer renderer = new FreemarkerRenderer(Optional.empty());
    private KubernetesClient client;

    @BeforeEach
    void start() {
        this.server.init();
        this.client = this.server.createClient();
        this.server.expect().post().withPath("/api/v1/namespaces/" + NAMESPACE + "/services").andReturn(201, new Service()).always();
        this.server.expect().post().withPath("/apis/batch/v1/namespaces/" + NAMESPACE + "/jobs")
                .andReturn(201, new io.fabric8.kubernetes.api.model.batch.v1.Job()).always();
    }

    @AfterEach
    void stop() {
        this.client.close();
        this.server.destroy();
    }

    private Map<String, Object> model(int executors) {
        SparkOptions options = (SparkOptions) TemplateModels.options("spark");
        options.setNumberExecutors(executors);
        Job job = TemplateModels.job(options);
        return TemplateModels.prepared(job);
    }

    @Test
    @DisplayName("3 executors: a headless Service, the master Job, the indexed Job of 3 workers; all owned by the driver; nothing else")
    void onlyAServiceAndTwoJobs() throws Exception {
        Map<String, Object> root = model(3);
        var driver = new JobBuilder().withMetadata(new ObjectMetaBuilder().withName("runkey-job").withUid("driver-uid").build()).build();

        KubernetesJobSchedulerAdapter.createSparkDistributedResources(this.client, this.renderer, root, NAMESPACE, driver);

        List<RecordedRequest> requests = new ArrayList<>();
        int count = this.server.getRequestCount();
        for (int i = 0; i < count; i++) {
            requests.add(this.server.takeRequest());
        }
        assertThat(requests).extracting(RecordedRequest::getMethod).containsOnly("POST");
        assertThat(requests).extracting(RecordedRequest::getPath).containsExactly(
                "/api/v1/namespaces/" + NAMESPACE + "/services",
                "/apis/batch/v1/namespaces/" + NAMESPACE + "/jobs",
                "/apis/batch/v1/namespaces/" + NAMESPACE + "/jobs");

        Service service = Serialization.unmarshal(requests.get(0).getUtf8Body(), Service.class);
        assertThat(service.getMetadata().getName()).isEqualTo("r-runkey");
        assertThat(service.getSpec().getClusterIP()).isEqualTo("None");
        assertThat(service.getSpec().getPublishNotReadyAddresses()).isTrue();
        assertThat(service.getSpec().getSelector()).containsEntry("graal.systems/member", "master").containsEntry("graal.systems/run-id", "run-id");
        owned(service.getMetadata().getOwnerReferences());

        var master = Serialization.unmarshal(requests.get(1).getUtf8Body(), io.fabric8.kubernetes.api.model.batch.v1.Job.class);
        var worker = Serialization.unmarshal(requests.get(2).getUtf8Body(), io.fabric8.kubernetes.api.model.batch.v1.Job.class);
        assertThat(master.getMetadata().getName()).isEqualTo("runkey-master");
        assertThat(worker.getMetadata().getName()).isEqualTo("runkey-worker");
        owned(master.getMetadata().getOwnerReferences());
        owned(worker.getMetadata().getOwnerReferences());
        assertThat(master.getSpec().getTemplate().getSpec().getHostname()).isEqualTo("master");
        assertThat(master.getSpec().getTemplate().getSpec().getSubdomain()).isEqualTo("r-runkey");
        assertThat(worker.getSpec().getCompletionMode()).isEqualTo("Indexed");
        assertThat(worker.getSpec().getCompletions()).isEqualTo(3);
        assertThat(worker.getSpec().getParallelism()).isEqualTo(3);
        assertThat(String.join(" ", worker.getSpec().getTemplate().getSpec().getContainers().getFirst().getArgs()))
                .contains("org.apache.spark.deploy.worker.Worker --cores 4")
                .contains("spark://master.r-runkey.graal-run.svc.cluster.local:7077");

        for (var member : List.of(master, worker)) {
            assertThat(member.getSpec().getBackoffLimit()).as("a member going down fails the run").isZero();
            assertThat(member.getSpec().getTemplate().getMetadata().getLabels())
                    .containsEntry("graal.systems/run-id", "run-id").containsEntry("run_id", "run-id")
                    .as("covered by the run's NetworkPolicy").containsKey("graal.systems/member");
            PodSpec pod = member.getSpec().getTemplate().getSpec();
            assertThat(pod.getServiceAccountName()).isEqualTo("graal-runner");
            assertThat(pod.getAutomountServiceAccountToken()).isFalse();
            assertThat(pod.getSecurityContext().getRunAsNonRoot()).isTrue();
            assertThat(pod.getSecurityContext().getSeccompProfile().getType()).isEqualTo("RuntimeDefault");
            for (Container container : pod.getContainers()) {
                assertThat(container.getSecurityContext().getReadOnlyRootFilesystem()).isTrue();
                assertThat(container.getSecurityContext().getAllowPrivilegeEscalation()).isFalse();
                assertThat(container.getSecurityContext().getCapabilities().getDrop()).containsExactly("ALL");
                List<EnvVar> fromSecret = container.getEnv().stream().filter(e -> e.getValueFrom() != null && e.getValueFrom().getSecretKeyRef() != null).toList();
                assertThat(fromSecret).as("only the spark.authenticate key of the run Secret").singleElement().satisfies(e -> {
                    assertThat(e.getName()).isEqualTo("_SPARK_AUTH_SECRET");
                    assertThat(e.getValueFrom().getSecretKeyRef().getName()).isEqualTo("key-run-credentials");
                    assertThat(e.getValueFrom().getSecretKeyRef().getKey()).isEqualTo("SPARK_AUTH_SECRET");
                });
                assertThat(container.getEnv()).filteredOn(e -> e.getValue() != null).noneMatch(e -> e.getValue().contains("secret"));
                assertThat(String.valueOf(container.getCommand()) + container.getArgs()).doesNotContain("spark.authenticate.secret");
            }
        }
    }

    @Test
    @DisplayName("executor logs: their stdout and stderr (under the work-dir) go to the worker output; exit code kept")
    void executorLogsReachTheWorkerOutput(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(java.nio.file.Files.isExecutable(java.nio.file.Path.of("/bin/bash")), "bash required");
        Map<String, Object> root = model(2);
        var driver = new JobBuilder().withMetadata(new ObjectMetaBuilder().withName("runkey-job").withUid("driver-uid").build()).build();
        KubernetesJobSchedulerAdapter.createSparkDistributedResources(this.client, this.renderer, root, NAMESPACE, driver);
        RecordedRequest request = null;
        for (int i = 0; i < 3; i++) {
            request = this.server.takeRequest();
        }
        var worker = Serialization.unmarshal(request.getUtf8Body(), io.fabric8.kubernetes.api.model.batch.v1.Job.class);
        String script = worker.getSpec().getTemplate().getSpec().getContainers().getFirst().getArgs().getFirst();

        // A fake Spark worker: it creates two executors under the work-dir, writes there, then exits with 3.
        java.nio.file.Path work = java.nio.file.Files.createDirectories(dir.resolve("work"));
        java.nio.file.Path fake = dir.resolve("spark-class");
        java.nio.file.Files.writeString(fake, """
                #!/bin/bash
                echo "worker: started"
                sleep 1
                mkdir -p WORK/app-1/0 WORK/app-1/1
                for i in 1 2; do echo "exec0 line $i" >> WORK/app-1/0/stdout; echo "exec1 error $i" >> WORK/app-1/1/stderr; sleep 0.3; done
                printf 'INFO CoarseGrainedExecutorBackend: Dri' >> WORK/app-1/1/stderr
                sleep 1.2
                printf 'ver commanded a shutdown\\n' >> WORK/app-1/1/stderr
                printf 'exec0 without newline' >> WORK/app-1/0/stdout
                exit 3
                """.replace("WORK", work.toString()));
        assertThat(fake.toFile().setExecutable(true)).isTrue();
        String local = script.replace("/opt/spark/bin/spark-class", fake.toString()).replace("/workspace/work", work.toString());

        // Output to a file, not to a pipe read afterwards: as root (CI pod), the uutils `cat`
        // (Ubuntu 26.04) writes with splice() and waits for a pipe that nobody drains — the test timed out at 30 s
        // (graal-api-vvxjd, 2026-10-23). In a pod, containerd reads the output continuously.
        java.nio.file.Path log = dir.resolve("worker.log");
        Process process = new ProcessBuilder("/bin/bash", "-c", local).redirectErrorStream(true).redirectOutput(log.toFile()).start();
        assertThat(process.waitFor(30, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        String output = java.nio.file.Files.readString(log);
        assertThat(process.exitValue()).as("the worker's code, not that of the copy").isEqualTo(3);
        assertThat(output).contains("worker: started", "exec0 line 1", "exec0 line 2", "exec1 error 1", "exec1 error 2");
        // #228: a line written in two goes comes out whole, only once, without fragments; the last line
        // without a newline is not lost.
        assertThat(output.lines().toList())
                .containsOnlyOnce("INFO CoarseGrainedExecutorBackend: Driver commanded a shutdown", "exec0 line 1",
                        "exec0 line 2", "exec1 error 1", "exec1 error 2", "exec0 without newline")
                .doesNotContain("ver commanded a shutdown", "INFO CoarseGrainedExecutorBackend: Dri");
    }

    private static void owned(List<OwnerReference> owners) {
        assertThat(owners).singleElement().satisfies(o -> {
            assertThat(o.getKind()).isEqualTo("Job");
            assertThat(o.getName()).isEqualTo("runkey-job");
            assertThat(o.getUid()).isEqualTo("driver-uid");
        });
    }

    @Test
    @DisplayName("the model: beyond 16 executors, capped to 16; a single executor, no distributed mode")
    void bounds() {
        SparkOptions options = (SparkOptions) TemplateModels.options("spark");
        options.setNumberExecutors(40);
        assertThat(SparkDistributedMode.model(options, TemplateModels.instanceTypes(), "k", NAMESPACE).orElseThrow())
                .containsEntry("workers", 16);
        options.setNumberExecutors(1);
        assertThat(SparkDistributedMode.model(options, TemplateModels.instanceTypes(), "k", NAMESPACE)).isEmpty();
    }

    @Test
    @DisplayName("driver run.sh: waits for the master, submits in client mode with spark.authenticate, with no secret on the command line")
    void driverSubmitsToTheMaster() throws Exception {
        String runSh = this.renderer.renderFromTemplateAsString("spark.run.sh.ftl", model(2));
        assertThat(runSh)
                .contains("/dev/tcp/'master.r-runkey.graal-run.svc.cluster.local'/7077")
                .contains("--master 'spark://master.r-runkey.graal-run.svc.cluster.local:7077'")
                .contains("--deploy-mode client")
                .contains("--conf spark.authenticate=true")
                .contains("--conf \"spark.driver.host=$POD_IP\"")
                .contains("--conf spark.cores.max=8")
                .doesNotContain("local[")
                // A single properties file (spark-submit reads only one): the catalog's one, 0600,
                // to which the secret is APPENDED (review of 2026-10-20, defect 7).
                .contains("CATALOG=(--properties-file \"$GRAAL_SPARK_PROPERTIES\")")
                .contains("(umask 077; printf 'spark.authenticate.secret %s\\n' \"$_SPARK_AUTH_SECRET\" >> \"$GRAAL_SPARK_PROPERTIES\")")
                .contains("  \"${CATALOG[@]}\" \\\n")
                .doesNotContain("spark-auth.conf")
                .doesNotContain("--conf spark.authenticate.secret")
                .doesNotContain("k8s://");
    }
}
