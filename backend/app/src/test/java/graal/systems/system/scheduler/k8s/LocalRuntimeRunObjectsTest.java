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
import graal.systems.system.DbtOptions;
import graal.systems.system.FileLibrary;
import graal.systems.system.FlinkOptions;
import graal.systems.system.Job;
import graal.systems.system.ResolvedLibrary;
import io.fabric8.kubernetes.api.model.ConfigMap;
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

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * dbt, Dask et Ray en mode LOCAL (D1, vague v1.1), et Flink (ADR 0044) : un run ne crée QUE sa
 * ConfigMap {@code run.sh} avant le Job — ni ServiceAccount, ni RoleBinding, ni CRD (RayCluster,
 * DaskCluster), ni ConfigMap {@code kubernetes.yaml} de {@code KubeCluster}, ni gabarits de pod
 * JobManager/TaskManager, ni Secret (règles 8 et 9 ; ADR 0018).
 *
 * <p>L'apiserver simulé n'accepte que {@code POST …/configmaps} : toute autre création lui arrive en
 * 404 et fait échouer {@code createLocalRuntimeResources}.</p>
 */
class LocalRuntimeRunObjectsTest {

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

    @ParameterizedTest(name = "{0} : une seule ConfigMap, rien d'autre")
    @CsvSource({"dbt, dbt.run.sh.yaml.ftl", "dask, dask.run.sh.yaml.ftl", "ray, ray.run.sh.yaml.ftl"})
    void onlyTheRunConfigMapIsCreated(String type, String template) throws Exception {
        Job job = TemplateModels.job(TemplateModels.options(type));
        Map<String, Object> root = TemplateModels.run(job);

        KubernetesJobSchedulerAdapter.createLocalRuntimeResources(this.client, this.renderer, root, NAMESPACE,
                TemplateModels.instanceTypes(), template);

        assertThat(this.server.getRequestCount()).isEqualTo(1);
        RecordedRequest request = this.server.takeRequest();
        assertThat(request.getMethod()).isEqualTo("POST");
        assertThat(request.getPath()).isEqualTo("/api/v1/namespaces/" + NAMESPACE + "/configmaps");
        ConfigMap configMap = Serialization.unmarshal(request.getUtf8Body(), ConfigMap.class);
        assertThat(configMap.getMetadata().getName()).isEqualTo("runkey-run-configmap");
        assertThat(configMap.getData()).containsOnlyKeys("run.sh");
        String runSh = configMap.getData().get("run.sh");
        assertThat(runSh).startsWith("#!/bin/bash")
                .doesNotContain("KubeCluster").doesNotContain("dask_kubernetes")
                .doesNotContain("svc.cluster.local").doesNotContain("ray job submit")
                .doesNotContain("serviceaccount").doesNotContain("identity-secret").doesNotContain("changeme");
        assertThat(root).containsKey("localRuntime");
    }

    @Test
    @DisplayName("dask : LocalCluster dans le pod, 2 threads et 90 % de 8 Gio ; valeurs utilisateur entre apostrophes, jamais dans le Python")
    void daskRunsALocalCluster() throws Exception {
        Map<String, Object> root = TemplateModels.prepared(TemplateModels.job(TemplateModels.options("dask")));
        String runSh = this.renderer.renderFromTemplateAsString("dask.run.sh.ftl", root);

        assertThat(runSh).contains("export GRAAL_CPUS=2")
                .contains("export GRAAL_DASK_MEMORY_LIMIT=7372MiB")
                .contains("export GRAAL_DASK_MODULE='pipeline.main'")
                .contains("export GRAAL_DASK_FUNCTION='run'")
                .contains("LocalCluster(n_workers=1, threads_per_worker=cpus")
                .contains("python3 /tmp/graal_dask_run.py 'arg0' 'arg1' 'run-arg0'")
                .contains("--target /tmp/graal-pylib")
                .doesNotContain("pipeline.main\")");
    }

    @Test
    @DisplayName("ray : tête locale sur 127.0.0.1, 2 CPU, magasin d'objets à 30 % ; le code de sortie est celui du programme")
    void rayStartsALocalHead() throws Exception {
        Map<String, Object> root = TemplateModels.prepared(TemplateModels.job(TemplateModels.options("ray")));
        String runSh = this.renderer.renderFromTemplateAsString("ray.run.sh.ftl", root);

        assertThat(runSh).contains("ray start --head --node-ip-address=127.0.0.1 --port=6379")
                .contains("--num-cpus=2 --object-store-memory=" + (2457L * 1048576))
                .contains("--temp-dir=/tmp/ray")
                .contains("export RAY_ADDRESS=127.0.0.1:6379")
                .contains("python3 -m 'pipeline.main' 'arg0' 'arg1' 'run-arg0'")
                .contains("EXIT_CODE=$?")
                .contains("ray stop --force");
    }

    @Test
    @DisplayName("dbt : run puis test, profils du projet, secrets du job en variables, résultats en dernière ligne")
    void dbtRunsEachCommandAndPublishesItsResults() throws Exception {
        DbtOptions options = (DbtOptions) TemplateModels.options("dbt");
        options.setCommand("run test");
        options.setTarget("demo");
        Map<String, Object> root = TemplateModels.prepared(TemplateModels.job(options));
        String runSh = this.renderer.renderFromTemplateAsString("dbt.run.sh.ftl", root);

        assertThat(runSh).contains("for COMMAND in 'run' 'test'; do")
                .contains("dbt --no-use-colors $COMMAND --project-dir \"$PROJECT_DIR\" --profiles-dir \"$PROFILES_DIR\" --target 'demo' 'arg0' 'arg1' 'run-arg0'")
                .contains("PROFILES_DIR=\"$PROJECT_DIR\"\n")
                .contains("export DBT_TARGET_PATH=/tmp/dbt/target")
                .contains("done < /workspace/secrets/unseal.properties")
                .contains("filter=\"data\"")
                .contains("print(\"GRAAL_RUN_RESULTS \" + payload, flush=True)")
                // le rapport d'exécution au format de la PLATEFORME : le vocabulaire de dbt est traduit dans le script
                .contains("print(\"GRAAL_RUN_REPORT \" + payload, flush=True)").contains("\"producer\": \"dbt\"")
                .doesNotContain("GRAAL_DBT_ARTIFACTS")
                .doesNotContain("dbt-ol").doesNotContain("OPENLINEAGE_URL").doesNotContain("/root/.dbt")
                // 2026-11-04 : le lignage par le journal, comme le low-code, jamais par un collecteur
                .contains("python3 /tmp/graal-dbt/openlineage.py \"$PROJECT_DIR\" \"$PROFILES_DIR\" 'demo' \"$EXIT_CODE\" $DONE");
        assertThat(runSh.indexOf("GRAAL_RUN_RESULTS")).isGreaterThan(runSh.indexOf("for COMMAND in"));
    }

    @Test
    @DisplayName("dbt : un dossier de profils relatif est relatif au projet ; l'ancien /root/.dbt veut dire « le projet »")
    void dbtProfilesDir() throws Exception {
        DbtOptions options = (DbtOptions) TemplateModels.options("dbt");
        options.setProfile("profils");
        String runSh = this.renderer.renderFromTemplateAsString("dbt.run.sh.ftl",
                TemplateModels.prepared(TemplateModels.job(options)));
        assertThat(runSh).contains("PROFILES_DIR=\"$PROJECT_DIR\"/'profils'");

        assertThat(LocalRuntimeMode.profilesDir("/root/.dbt")).isEmpty();
        assertThat(LocalRuntimeMode.profilesDir(null)).isEmpty();
        assertThat(LocalRuntimeMode.profilesDir("/workspace/project/conf")).isEqualTo("/workspace/project/conf");
    }

    @Test
    @DisplayName("flink : une seule ConfigMap, ni gabarits de pod, ni run-application, ni ServiceAccount, ni kubeconfig")
    void flinkCreatesOnlyItsRunConfigMap() throws Exception {
        Job job = TemplateModels.job(TemplateModels.options("flink"));
        FlinkOptions options = (FlinkOptions) job.getOptions();
        Map<String, Object> root = TemplateModels.run(job);
        ResolvedLibrary main = library(options.getMainLibrary(), "target/pipeline.jar");
        ResolvedLibrary extra = library(new FileLibrary(), "lib/extra.jar");

        KubernetesJobSchedulerAdapter.createFlinkLocalResources(this.client, this.renderer, root, NAMESPACE,
                TemplateModels.instanceTypes(), job, List.of(extra, main));

        assertThat(this.server.getRequestCount()).isEqualTo(1);
        RecordedRequest request = this.server.takeRequest();
        assertThat(request.getPath()).isEqualTo("/api/v1/namespaces/" + NAMESPACE + "/configmaps");
        ConfigMap configMap = Serialization.unmarshal(request.getUtf8Body(), ConfigMap.class);
        assertThat(configMap.getMetadata().getName()).isEqualTo("runkey-run-configmap");
        assertThat(configMap.getData()).containsOnlyKeys("run.sh");
        assertThat(configMap.getData().get("run.sh")).startsWith("#!/bin/bash")
                .contains("/opt/flink/bin/flink run -t local")
                .doesNotContain("run-application").doesNotContain("kubernetes-application")
                .doesNotContain("service-account").doesNotContain("kubeconfig").doesNotContain("KUBECONFIG")
                .doesNotContain("pod-template").doesNotContain("pull-secrets");
        assertThat(root.get("main_file")).isSameAs(main);
        assertThat((List<Object>) root.get("libraries")).containsExactly(extra);
    }

    @Test
    @DisplayName("flink : 2 slots et parallélisme 2 (l'instance, pas le nœud), -Xmx à 70 % de 8 Gio, conf de déploiement écartée")
    void flinkRunsAMiniClusterSizedByTheInstance() throws Exception {
        FlinkOptions options = (FlinkOptions) TemplateModels.options("flink");
        options.setConf(new TreeMap<>(Map.of(
                "execution.target", "kubernetes-application",
                "kubernetes.namespace", "kube-system",
                "high-availability.type", "kubernetes",
                "jobmanager.rpc.address", "ailleurs",
                "taskmanager.numberOfTaskSlots", "64",
                "parallelism.default", "64",
                "pipeline.name", "comptage")));
        Map<String, Object> root = TemplateModels.prepared(TemplateModels.job(options));
        String runSh = this.renderer.renderFromTemplateAsString("flink.run.sh.ftl", root);

        assertThat(runSh).contains("export JVM_ARGS=\"-Xmx5734m -Djava.io.tmpdir=/tmp/flink-tmp\"")
                .contains("export FLINK_CONF_DIR=/tmp/flink-conf")
                .contains("cp /opt/flink/conf/log4j-console.properties /tmp/flink-conf/log4j-cli.properties")
                .contains("-Dtaskmanager.numberOfTaskSlots=2 \\\n")
                .contains("-Dparallelism.default=2 \\\n")
                .contains("'-Dpipeline.name=comptage'")
                .contains("-C 'file:///workspace/lib/extra.jar'")
                .contains("-c 'fr.example.Pipeline'")
                .contains("'/workspace/target/pipeline.jar' 'arg0' 'arg1' 'run-arg0'")
                .contains("conf ignoree (sans objet dans un seul pod) : %s\\n' 'execution.target, high-availability.type, "
                        + "jobmanager.rpc.address, kubernetes.namespace, parallelism.default, taskmanager.numberOfTaskSlots'")
                .doesNotContain("kube-system").doesNotContain("ailleurs").doesNotContain("=64");
    }

    @Test
    @DisplayName("flink : sans instanceType, le pod prend la taille du JobManager ; TaskManagers ignorés")
    void flinkFallsBackToTheJobManagerInstance() {
        FlinkOptions options = (FlinkOptions) TemplateModels.options("flink");
        options.setInstanceType(null);
        options.setJobManagerInstanceType(TemplateModels.BIG_INSTANCE_TYPE);
        Map<String, Object> model = LocalRuntimeMode.model(options, TemplateModels.instanceTypes());
        assertThat(model).containsEntry("cpus", 4).containsEntry("flinkHeapMb", 11468L);
        assertThat(options.getInstanceType()).isEqualTo(TemplateModels.BIG_INSTANCE_TYPE);
        assertThat(LocalRuntimeMode.flinkIgnored("kubernetes.container.image")).isTrue();
        assertThat(LocalRuntimeMode.flinkIgnored("high-availability")).isTrue();
        assertThat(LocalRuntimeMode.flinkIgnored("state.backend.type")).isFalse();
    }

    private static ResolvedLibrary library(graal.systems.system.Library library, String name) {
        ResolvedLibrary resolved = new ResolvedLibrary();
        resolved.setLibrary(library);
        resolved.setName(name);
        return resolved;
    }

    @Test
    @DisplayName("le modèle local : jamais 0 CPU, et l'instance absente donne 1 CPU / 1 Gio")
    @SuppressWarnings("unchecked")
    void localModelBounds() {
        Map<String, Object> model = LocalRuntimeMode.model(TemplateModels.options("dask"), Map.of());
        assertThat(model).containsEntry("cpus", 1).containsEntry("memoryMb", 1024L).containsEntry("daskMemoryMb", 921L);
        Map<String, Object> ray = LocalRuntimeMode.model(TemplateModels.options("ray"), TemplateModels.instanceTypes());
        assertThat(ray).containsEntry("cpus", 2).containsEntry("rayObjectStoreMb", 2457L).containsEntry("shmMb", 2521L);
        assertThat((List<Object>) LocalRuntimeMode.model(TemplateModels.options("dbt"), Map.of()).get("dbtCommands"))
                .containsExactly("run");
    }
}
