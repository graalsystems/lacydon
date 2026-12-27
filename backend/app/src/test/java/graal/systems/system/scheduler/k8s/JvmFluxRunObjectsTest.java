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
import graal.systems.core.InternalException;
import graal.systems.system.BeamOptions;
import graal.systems.system.FileLibrary;
import graal.systems.system.FlinkClusterSpec;
import graal.systems.system.FlinkOptions;
import graal.systems.system.Job;
import graal.systems.system.JvmOptions;
import graal.systems.system.Options;
import graal.systems.system.PulsarJobOptions;
import graal.systems.system.ResolvedLibrary;
import graal.systems.system.RunFootprint;
import graal.systems.system.SqoopCommand;
import graal.systems.system.SqoopOptions;
import graal.systems.system.domain.EventManager;
import io.fabric8.kubernetes.api.model.ConfigMap;
import io.fabric8.kubernetes.api.model.Service;
import io.fabric8.kubernetes.api.model.apps.Deployment;
import io.fabric8.kubernetes.api.model.batch.v1.JobBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.server.mock.KubernetesMockServer;
import io.fabric8.kubernetes.client.utils.Serialization;
import io.fabric8.mockwebserver.http.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Lot L04 (2026-10-10): the JVM, streaming and Hadoop types of the §0 registry, and the run's standalone Flink
 * cluster (ADR 0044, second step). Against a MOCK apiserver that refuses everything that is not
 * expected: a run creates only its {@code run.sh} ConfigMap (and that of the Flink cluster scripts),
 * then — after its Job — the cluster's Service and two Deployments, owned by it. No
 * ServiceAccount, no RoleBinding, no Secret, no CRD.
 */
class JvmFluxRunObjectsTest {

    private static final String NAMESPACE = "graal-run";

    private final KubernetesMockServer server = new KubernetesMockServer(false);
    private final FreemarkerRenderer renderer = new FreemarkerRenderer(Optional.empty());
    private KubernetesClient client;

    @BeforeEach
    void start() {
        this.server.init();
        this.client = this.server.createClient();
        this.server.expect().post().withPath("/api/v1/namespaces/" + NAMESPACE + "/configmaps")
                .andReturn(201, new ConfigMap()).always();
    }

    @AfterEach
    void stop() {
        this.client.close();
        this.server.destroy();
    }

    private static ResolvedLibrary library(Object library, String name) {
        ResolvedLibrary resolved = new ResolvedLibrary();
        resolved.setLibrary((graal.systems.system.Library) library);
        resolved.setName(name);
        return resolved;
    }

    private List<ConfigMap> createJvmFamily(String type) throws Exception {
        Job job = TemplateModels.job(TemplateModels.options(type));
        Map<String, Object> root = TemplateModels.prepared(job);
        Options options = job.getOptions();
        List<ResolvedLibrary> libraries = new ArrayList<>();
        if (options instanceof JvmOptions jvm) {
            libraries.add(library(jvm.getMainLibrary(), "app/main.jar"));
            libraries.add(library(new FileLibrary(), "lib/extra.jar"));
        }
        KubernetesJobSchedulerAdapter.createJvmFamilyResources(this.client, this.renderer, root, NAMESPACE,
                TemplateModels.instanceTypes(), job, libraries);
        List<ConfigMap> created = new ArrayList<>();
        int count = this.server.getRequestCount();
        for (int i = 0; i < count; i++) {
            RecordedRequest request = this.server.takeRequest();
            assertThat(request.getMethod()).isEqualTo("POST");
            assertThat(request.getPath()).isEqualTo("/api/v1/namespaces/" + NAMESPACE + "/configmaps");
            created.add(Serialization.unmarshal(request.getUtf8Body(), ConfigMap.class));
        }
        return created;
    }

    @ParameterizedTest(name = "{0}: a single run.sh ConfigMap, launch '{1}'")
    @CsvSource(delimiter = '|', value = {
            "spring-batch | java -Xmx5734m -XX:ActiveProcessorCount=2",
            "spring-cloud-data-flow | '-Dspring.cloud.task.name=task-daily'",
            "akka-data-pipeline | -cp \"$CP\" 'fr.example.Main'",
            "beam | '--runner=DirectRunner'",
            "apachehadoop | /opt/hadoop/bin/hadoop jar '/workspace/app/main.jar'",
            "apachemapreduce | -D 'spring.profiles.active=prod'",
            "pulsar | /usr/local/bin/graal-pulsar-start --advertised-address 127.0.0.1",
            "apachesqoop | /tmp/graal-sqoop/sqoop_facade.py",
            "hive | /opt/spark/bin/spark-sql"})
    void onlyTheRunConfigMapIsCreated(String type, String expected) throws Exception {
        List<ConfigMap> created = createJvmFamily(type);
        assertThat(created).hasSize(1);
        ConfigMap configMap = created.getFirst();
        assertThat(configMap.getMetadata().getName()).isEqualTo("runkey-run-configmap");
        assertThat(configMap.getData()).containsOnlyKeys("run.sh");
        assertThat(configMap.getData().get("run.sh")).startsWith("#!/bin/bash").contains(expected)
                .doesNotContain("serviceaccount").doesNotContain("kubeconfig").doesNotContain("changeme")
                .doesNotContain("identity-secret");
    }

    @Test
    @DisplayName("beam on FlinkRunner: the cluster scripts ConfigMap, then run.sh that waits for the cluster and targets fjm-<key>")
    void beamOnFlinkCreatesTheClusterScriptsFirst() throws Exception {
        List<ConfigMap> created = createJvmFamily("beam-flink");
        assertThat(created).extracting(c -> c.getMetadata().getName())
                .containsExactly("runkey-flink-configmap", "runkey-run-configmap");
        assertThat(created.getFirst().getData()).containsOnlyKeys("jobmanager.sh", "taskmanager.sh");
        String runSh = created.get(1).getData().get("run.sh");
        assertThat(runSh).contains("FLINK_REST='http://fjm-runkey:8081'")
                .contains("'--runner=FlinkRunner'").contains("'--flinkMaster=fjm-runkey:8081'")
                // 2 TaskManagers with 4 cores: parallelism 8.
                .contains("--parallelism=8").contains("CP=\"$CP:/opt/beam/lib/*\"");
        assertThat(runSh.indexOf("until flink_ready; do")).isLessThan(runSh.indexOf("'--runner=FlinkRunner'"));
    }

    @Test
    @DisplayName("beam python, DirectRunner (§3.22): one run.sh ConfigMap, python3 of the file, workers in multi_processing")
    void beamPythonDirect() throws Exception {
        List<ConfigMap> created = createJvmFamily("beam-python");
        assertThat(created).extracting(c -> c.getMetadata().getName()).containsExactly("runkey-run-configmap");
        String runSh = created.getFirst().getData().get("run.sh");
        assertThat(runSh).contains("python3 '/workspace/pipelines/count.py'").contains("'--runner=DirectRunner'")
                .contains("--direct_num_workers=2").contains("--direct_running_mode=multi_processing")
                .doesNotContain("java ").doesNotContain("FlinkRunner").doesNotContain("flink_ready")
                // DirectRunner: the DoFns run in this pod, the prelude is enough; nothing is staged.
                .doesNotContain("extra_package").doesNotContain("graal-beam-wheels");
    }

    @Test
    @DisplayName("beam python on FlinkRunner (§3.22): cluster scripts, flink-beam TaskManagers (60% for Flink), driver through the preloaded job server")
    void beamPythonOnFlink() throws Exception {
        List<ConfigMap> created = createJvmFamily("beam-python-flink");
        assertThat(created).extracting(c -> c.getMetadata().getName())
                .containsExactly("runkey-flink-configmap", "runkey-run-configmap");
        // TaskManager G8 (16 GiB): 60 % for Flink, the rest for the Python SDK harnesses (boot, PROCESS mode).
        assertThat(created.getFirst().getData().get("taskmanager.sh")).contains("taskmanager.memory.process.size=9830m");
        String runSh = created.get(1).getData().get("run.sh");
        assertThat(runSh).contains("FLINK_REST='http://fjm-runkey:8081'")
                .contains("'--runner=FlinkRunner'").contains("'--flink_master=fjm-runkey:8081'").contains("--parallelism=8")
                .contains("--flink_job_server_jar=\"$JOB_SERVER_JAR\"").contains("--flink_submit_uber_jar")
                .contains("--environment_type=PROCESS")
                // 2026-11-10: the harness never opens a pip index; it finds the staged packages (/tmp/staged).
                .contains("--environment_config='{\"command\":\"/opt/apache/beam/boot\",\"env\":{\"PIP_NO_INDEX\":\"1\",\"PIP_FIND_LINKS\":\"/tmp/staged\"}}'")
                .contains("\"${EXTRA_PACKAGES[@]}\"")
                // Neither requirements (pip download in the driver, network pip in the harness) nor setup_file (sdist rebuilt
                // by the harness): only wheels, built here offline.
                .doesNotContain("--requirements_file").doesNotContain("--setup_file")
                .contains("--no-deps --no-build-isolation --no-index")
                .doesNotContain("direct_num_workers");
        assertThat(runSh.indexOf("until flink_ready; do")).isLessThan(runSh.indexOf("'--runner=FlinkRunner'"));

        Map<String, Object> root = TemplateModels.prepared(TemplateModels.job(TemplateModels.options("beam-python-flink")));
        String taskManager = this.renderer.renderFromTemplateAsString("flink.taskmanager.deployment.yaml.ftl",
                TemplateTypes.withJobType(root));
        String jobManager = this.renderer.renderFromTemplateAsString("flink.jobmanager.deployment.yaml.ftl",
                TemplateTypes.withJobType(root));
        assertThat(taskManager).contains("image: registry.example.com/graal-runtime/flink-beam:1");
        assertThat(jobManager).contains("image: registry.example.com/graal-runtime/flink:1").doesNotContain("flink-beam");
    }

    @Test
    @DisplayName("flink standalone: cluster scripts then client run.sh (flink run -m), never -t local; an extra jar is refused")
    void flinkStandaloneIsAClientOfItsCluster() throws Exception {
        Job job = TemplateModels.job(TemplateModels.options("flink-standalone"));
        FlinkOptions options = (FlinkOptions) job.getOptions();
        Map<String, Object> root = TemplateModels.prepared(job);
        ResolvedLibrary main = library(options.getMainLibrary(), "target/pipeline.jar");

        KubernetesJobSchedulerAdapter.createFlinkLocalResources(this.client, this.renderer, root, NAMESPACE,
                TemplateModels.instanceTypes(), job, List.of(main));

        assertThat(this.server.getRequestCount()).isEqualTo(2);
        ConfigMap scripts = Serialization.unmarshal(this.server.takeRequest().getUtf8Body(), ConfigMap.class);
        ConfigMap runSh = Serialization.unmarshal(this.server.takeRequest().getUtf8Body(), ConfigMap.class);
        assertThat(scripts.getMetadata().getName()).isEqualTo("runkey-flink-configmap");
        assertThat(scripts.getData().get("jobmanager.sh"))
                .contains("exec /opt/flink/bin/jobmanager.sh start-foreground")
                .contains("-D jobmanager.rpc.address=fjm-runkey")
                // 90 % of 8 GiB.
                .contains("-D jobmanager.memory.process.size=7372m")
                .contains("-D 'pipeline.name=count'").contains("-D 'state.backend.type=hashmap'")
                // rest.port is set by the cluster: the user's value is discarded.
                .doesNotContain("9999");
        assertThat(scripts.getData().get("taskmanager.sh"))
                .contains("-D taskmanager.numberOfTaskSlots=4").contains("-D taskmanager.memory.process.size=14745m")
                .contains("-D taskmanager.host=$POD_IP");
        assertThat(runSh.getData().get("run.sh"))
                .contains("/opt/flink/bin/flink run -m 'fjm-runkey:8081'").contains("-p 8")
                .doesNotContain("run -t local").doesNotContain("-C 'file:");

        Map<String, Object> again = TemplateModels.prepared(TemplateModels.job(TemplateModels.options("flink-standalone")));
        ResolvedLibrary extra = library(new FileLibrary(), "lib/extra.jar");
        assertThatThrownBy(() -> KubernetesJobSchedulerAdapter.createFlinkLocalResources(this.client, this.renderer, again,
                NAMESPACE, TemplateModels.instanceTypes(), job, List.of(main, extra)))
                .isInstanceOf(InternalException.class).hasMessageContaining("a single jar");
    }

    @Test
    @DisplayName("Flink cluster: Service fjm-<key> then JobManager and TaskManagers Deployments, all owned by the run's Job")
    void theClusterIsOwnedByTheRunJob() throws Exception {
        this.server.expect().post().withPath("/api/v1/namespaces/" + NAMESPACE + "/services").andReturn(201, new Service()).always();
        this.server.expect().post().withPath("/apis/apps/v1/namespaces/" + NAMESPACE + "/deployments").andReturn(201, new Deployment()).always();
        Map<String, Object> root = TemplateModels.prepared(TemplateModels.job(TemplateModels.options("flink-standalone")));
        io.fabric8.kubernetes.api.model.batch.v1.Job owner = new JobBuilder().withNewMetadata().withName("runkey-job")
                .withUid("job-uid").endMetadata().build();

        RunFlinkCluster.deploy(this.client, this.renderer, root, NAMESPACE, owner);

        assertThat(this.server.getRequestCount()).isEqualTo(3);
        Service service = Serialization.unmarshal(this.server.takeRequest().getUtf8Body(), Service.class);
        Deployment jobManager = Serialization.unmarshal(this.server.takeRequest().getUtf8Body(), Deployment.class);
        Deployment taskManagers = Serialization.unmarshal(this.server.takeRequest().getUtf8Body(), Deployment.class);
        assertThat(service.getMetadata().getName()).isEqualTo("fjm-runkey");
        assertThat(service.getSpec().getSelector()).containsEntry("run_id", "run-id").containsEntry("flink_role", "jobmanager");
        assertThat(service.getSpec().getPorts()).extracting(p -> p.getPort()).containsExactly(6123, 6124, 8081);
        assertThat(jobManager.getMetadata().getName()).isEqualTo("fjm-runkey");
        assertThat(jobManager.getSpec().getReplicas()).isEqualTo(1);
        assertThat(taskManagers.getMetadata().getName()).isEqualTo("ftm-runkey");
        assertThat(taskManagers.getSpec().getReplicas()).isEqualTo(2);
        for (io.fabric8.kubernetes.api.model.HasMetadata object : List.of(service, jobManager, taskManagers)) {
            assertThat(object.getMetadata().getOwnerReferences()).singleElement()
                    .satisfies(ref -> {
                        assertThat(ref.getKind()).isEqualTo("Job");
                        assertThat(ref.getUid()).isEqualTo("job-uid");
                    });
            assertThat(object.getMetadata().getLabels()).containsEntry("run_id", "run-id").containsEntry("job_id", "job-id");
        }
        for (Deployment deployment : List.of(jobManager, taskManagers)) {
            assertThat(deployment.getSpec().getTemplate().getMetadata().getLabels())
                    .containsEntry(RunNetworkPolicies.RUN_LABEL, "run-id");
            assertThat(deployment.getSpec().getTemplate().getSpec().getAutomountServiceAccountToken()).isFalse();
        }
    }

    @Test
    @DisplayName("Flink cluster refused by the apiserver: the run's Job is deleted, the error propagates")
    void aRefusedClusterDeletesTheRunJob() {
        this.server.expect().post().withPath("/api/v1/namespaces/" + NAMESPACE + "/services").andReturn(403, "{}").always();
        this.server.expect().delete().withPath("/apis/batch/v1/namespaces/" + NAMESPACE + "/jobs/runkey-job").andReturn(200, "{}").once();
        Map<String, Object> root = TemplateModels.prepared(TemplateModels.job(TemplateModels.options("flink-standalone")));
        io.fabric8.kubernetes.api.model.batch.v1.Job owner = new JobBuilder().withNewMetadata().withName("runkey-job")
                .withNamespace(NAMESPACE).withUid("job-uid").endMetadata().build();

        assertThatThrownBy(() -> RunFlinkCluster.deploy(this.client, this.renderer, root, NAMESPACE, owner))
                .isInstanceOf(RuntimeException.class);
        List<String> methods = new ArrayList<>();
        int count = this.server.getRequestCount();
        for (int i = 0; i < count; i++) {
            try {
                RecordedRequest request = this.server.takeRequest();
                methods.add(request.getMethod() + " " + request.getPath());
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        }
        assertThat(methods).anyMatch(m -> m.startsWith("DELETE /apis/batch/v1/namespaces/" + NAMESPACE + "/jobs/runkey-job"));
    }

    @Test
    @DisplayName("FlinkClusterSpec: local without TaskManager, standalone from 1; default instance types = instance_type")
    void flinkClusterSpec() {
        FlinkOptions flink = new FlinkOptions();
        flink.setInstanceType("D2");
        assertThat(FlinkClusterSpec.of(flink)).isEmpty();
        flink.setNumberTaskManagers("0");
        assertThat(FlinkClusterSpec.of(flink)).isEmpty();
        flink.setNumberTaskManagers("3.0");
        assertThat(FlinkClusterSpec.of(flink)).contains(new FlinkClusterSpec("D2", "D2", 3));
        flink.setTaskManagerInstanceType("G0");
        assertThat(FlinkClusterSpec.of(flink)).contains(new FlinkClusterSpec("D2", "G0", 3));
        flink.setNumberTaskManagers("three");
        assertThatThrownBy(() -> FlinkClusterSpec.of(flink)).isInstanceOf(IllegalArgumentException.class);

        BeamOptions beam = new BeamOptions();
        beam.setInstanceType("D2");
        assertThat(FlinkClusterSpec.of(beam)).isEmpty();
        beam.setRunner("FLINK");
        assertThat(FlinkClusterSpec.of(beam)).contains(new FlinkClusterSpec("D2", "D2", 1));
    }

    @Test
    @DisplayName("quotas and billing: a Flink cluster counts its client, its JobManager and its TaskManagers")
    void theClusterIsCountedForQuotasAndBilling() {
        Job job = TemplateModels.job(TemplateModels.options("flink-standalone"));
        FlinkOptions flink = (FlinkOptions) job.getOptions();
        flink.setJobManagerInstanceType(TemplateModels.INSTANCE_TYPE);
        flink.setTaskManagerInstanceType(TemplateModels.BIG_INSTANCE_TYPE);
        // client G4 (2 CPU, 8 GiB) + JobManager G4 + 2 TaskManagers G8 (4 CPU, 16 GiB).
        assertThat(RunFootprint.of(job, TemplateModels.instanceTypes()))
                .isEqualTo(new RunFootprint(2000 + 2000 + 2 * 4000, 8192 + 8192 + 2 * 16384));
        assertThat(EventManager.getInstanceTypes(job))
                .containsEntry(TemplateModels.INSTANCE_TYPE, 2).containsEntry(TemplateModels.BIG_INSTANCE_TYPE, 2);

        flink.setNumberTaskManagers(null);
        assertThat(RunFootprint.of(job, TemplateModels.instanceTypes())).isEqualTo(new RunFootprint(2000, 8192));
        assertThat(EventManager.getInstanceTypes(job)).containsOnlyKeys(TemplateModels.INSTANCE_TYPE);
    }

    @Test
    @DisplayName("Sqoop: words without a shell, tool from the list, never a password on the line")
    void sqoopCommand() {
        assertThat(SqoopCommand.parse("import --connect 'jdbc:postgresql://h:5432/d?x=1&y=2' --query \"SELECT * FROM t WHERE \\$CONDITIONS\" -m 1"))
                .containsExactly("import", "--connect", "jdbc:postgresql://h:5432/d?x=1&y=2", "--query",
                        "SELECT * FROM t WHERE $CONDITIONS", "-m", "1");
        assertThat(SqoopCommand.parse("eval --query $(id)")).containsExactly("eval", "--query", "$(id)");
        assertThatThrownBy(() -> SqoopCommand.parse("job --exec x")).hasMessageContaining("Sqoop tool 'job' refused");
        assertThatThrownBy(() -> SqoopCommand.parse("import --hbase-table t")).hasMessageContaining("not supported");
        assertThatThrownBy(() -> SqoopCommand.parse("import --table")).hasMessageContaining("expects a value");
        assertThatThrownBy(() -> SqoopCommand.parse("import --password secret")).hasMessageContaining("--password");
        assertThatThrownBy(() -> SqoopCommand.parse("import --password=secret")).hasMessageContaining("--password");
        assertThatThrownBy(() -> SqoopCommand.parse("import -P")).hasMessageContaining("-P");
        assertThatThrownBy(() -> SqoopCommand.parse("import --password-file /etc/shadow")).hasMessageContaining("--password-file");
        assertThatThrownBy(() -> SqoopCommand.parse("import 'unclosed")).hasMessageContaining("unclosed");
        assertThatThrownBy(() -> SqoopCommand.parse("  ")).hasMessageContaining("is required");

        SqoopOptions options = (SqoopOptions) TemplateModels.options("apachesqoop");
        options.setPasswordEnv("X$(id)");
        assertThatThrownBy(() -> JvmRuntimeMode.model("k", options, TemplateModels.instanceTypes()))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("password_env");
    }

    @Test
    @DisplayName("Pulsar: a short name becomes persistent://public/default/<name>, a full URL passes, the rest is refused")
    void pulsarTopics() {
        assertThat(PulsarJobOptions.normalizedTopics(List.of("inputs", " ", "non-persistent://t/ns/s")))
                .containsExactly("persistent://public/default/inputs", "non-persistent://t/ns/s");
        assertThat(PulsarJobOptions.normalizedTopics(null)).isEmpty();
        assertThatThrownBy(() -> PulsarJobOptions.normalizedTopics(List.of("a b"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> PulsarJobOptions.normalizedTopics(List.of("$(id)"))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("sizes: -Xmx at 70% of the instance; Pulsar shares the pod (broker 35% + 20% direct, program 25%)")
    void sizes() {
        Map<String, Object> jvm = JvmRuntimeMode.model("k", TemplateModels.options("spring-batch"), TemplateModels.instanceTypes());
        assertThat(jvm).containsEntry("cpus", 2).containsEntry("heapMb", 5734L)
                .containsEntry("properties", new TreeMap<>(Map.of("file.encoding", "UTF-8", "spring.profiles.active", "prod")));
        Map<String, Object> pulsar = JvmRuntimeMode.model("k", TemplateModels.options("pulsar"), TemplateModels.instanceTypes());
        assertThat(pulsar).containsEntry("brokerHeapMb", 2867L).containsEntry("brokerDirectMb", 1638L)
                .containsEntry("clientHeapMb", 2048L);
        Map<String, Object> hive = JvmRuntimeMode.model("k", TemplateModels.options("hive"), TemplateModels.instanceTypes());
        assertThat(hive).containsEntry("cores", 2).containsEntry("ignoredConf", List.of("spark.master"))
                .containsEntry("conf", new TreeMap<>(Map.of("spark.sql.shuffle.partitions", "4")));
    }
}
