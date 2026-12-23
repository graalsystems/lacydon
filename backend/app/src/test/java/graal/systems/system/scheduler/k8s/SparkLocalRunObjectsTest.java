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
import graal.systems.system.FileLibrary;
import graal.systems.system.Job;
import graal.systems.system.ResolvedLibrary;
import graal.systems.system.SparkOptions;
import io.fabric8.kubernetes.api.model.ConfigMap;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.server.mock.KubernetesMockServer;
import io.fabric8.kubernetes.client.utils.Serialization;
import io.fabric8.mockwebserver.http.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A Spark run in LOCAL mode (decision D1, 2026-09-29) creates ONLY its three ConfigMaps, then the Job
 * from {@code job.yaml.ftl}: no ServiceAccount, no RoleBinding, no pod template, no Secret.
 *
 * <p>The mock apiserver accepts only {@code POST …/configmaps}: any other creation (an SA
 * {@code <jobId>-sa}, a RoleBinding, the former {@code <key>-secret} Secret) gets a 404 and makes
 * {@code createSparkLocalResources} fail. Each received request is then reread one by one.</p>
 */
class SparkLocalRunObjectsTest {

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

    @Test
    @DisplayName("a spark run creates only its ConfigMaps: no SA, no RoleBinding, no pod template, no Secret")
    void onlyConfigMapsAreCreated() throws Exception {
        SparkOptions options = (SparkOptions) TemplateModels.options("spark");
        Job job = TemplateModels.job(options);
        Map<String, Object> root = TemplateModels.run(job);

        KubernetesJobSchedulerAdapter.createSparkLocalResources(this.client, this.renderer, job,
                libraries(options), root, NAMESPACE, TemplateModels.instanceTypes());

        List<String> names = new ArrayList<>();
        int count = this.server.getRequestCount();
        for (int i = 0; i < count; i++) {
            RecordedRequest request = this.server.takeRequest();
            assertThat(request.getMethod()).isEqualTo("POST");
            assertThat(request.getPath()).isEqualTo("/api/v1/namespaces/" + NAMESPACE + "/configmaps");
            ConfigMap configMap = Serialization.unmarshal(request.getUtf8Body(), ConfigMap.class);
            names.add(configMap.getMetadata().getName());
            assertThat(configMap.getData().keySet()).noneMatch(k -> k.contains("pod-template"));
        }
        assertThat(names).containsExactlyInAnyOrder(
                "runkey-log4j-configmap", "runkey-log4j2-configmap", "runkey-run-configmap");
    }

    @Test
    @DisplayName("run.sh submits in local[N], without k8s:// or ServiceAccount token, and discards the spark.kubernetes.* conf")
    void runShSubmitsLocally() throws Exception {
        SparkOptions options = (SparkOptions) TemplateModels.options("spark");
        options.setNumberExecutors(1); // a single executor requested: LOCAL mode (distributed: SparkDistributedRunObjectsTest)
        options.setConf(new TreeMap<>(Map.of(
                "spark.sql.shuffle.partitions", "8",
                "spark.kubernetes.namespace", "other",
                "spark.master", "k8s://https://elsewhere",
                "spark.executor.instances", "12")));
        Job job = TemplateModels.job(options);
        Map<String, Object> root = TemplateModels.prepared(job);

        String runSh = this.renderer.renderFromTemplateAsString("spark.run.sh.ftl", root);

        // The instance of the model's pod (Standard_General_G4_v1): 2 cores, 8 GB → 60 % for the heap.
        assertThat(runSh).startsWith("#!/bin/bash")
                .contains("--master local[2]")
                .contains("--driver-memory 4915m")
                .contains("--conf spark.local.dir=/tmp/spark-local")
                .contains("--conf spark.jars.ivy=/tmp/spark-ivy")
                .contains("--conf 'spark.sql.shuffle.partitions=8'")
                .doesNotContain("k8s://")
                .doesNotContain("--deploy-mode cluster")
                .doesNotContain("serviceaccount")
                .doesNotContain("podTemplate")
                .doesNotContainPattern("--conf '?spark\\.kubernetes\\.")
                .doesNotContainPattern("--conf '?spark\\.executor\\.instances")
                .doesNotContainPattern("--conf '?spark\\.master")
                .doesNotContain("spark.authenticate");
        assertThat(runSh).contains("conf ignored (not applicable in a single pod): %s\\n' 'spark.executor.instances, spark.kubernetes.namespace, spark.master'");
    }

    @Test
    @DisplayName("user spark.redaction.regex discarded (Spark and hive): it cannot unmask the run token (review of 2026-10-20)")
    void userConfCannotRedefineTheRedactionRegex() throws Exception {
        SparkOptions options = (SparkOptions) TemplateModels.options("spark");
        options.setNumberExecutors(1);
        options.setConf(new TreeMap<>(Map.of("spark.redaction.regex", "(?i)nothing", " spark.redaction.regex ", "x",
                "spark.sql.shuffle.partitions", "8")));
        String runSh = this.renderer.renderFromTemplateAsString("spark.run.sh.ftl", TemplateModels.prepared(TemplateModels.job(options)));
        assertThat(runSh).doesNotContainPattern("--conf '?\\s*spark\\.redaction")
                .contains("--conf 'spark.sql.shuffle.partitions=8'")
                .contains("conf reserved by the platform, ignored (masking of run secrets in the logs): %s\\n' ' spark.redaction.regex , spark.redaction.regex'");
        assertThat(SparkLocalMode.model(options, TemplateModels.instanceTypes()))
                .containsEntry("reservedConf", List.of(" spark.redaction.regex ", "spark.redaction.regex"));

        graal.systems.system.HiveOptions hive = (graal.systems.system.HiveOptions) TemplateModels.options("hive");
        hive.setConf(new java.util.HashMap<>(Map.of("spark.redaction.regex", "(?i)nothing")));
        Map<String, Object> model = JvmRuntimeMode.model("k", hive, TemplateModels.instanceTypes());
        assertThat(model).containsEntry("reservedConf", List.of("spark.redaction.regex"));
        assertThat(((Map<?, ?>) model.get("conf")).containsKey("spark.redaction.regex")).isFalse();
    }

    @Test
    @DisplayName("the spark Job: platform SA without token, no pod template volume, read-only rootfs")
    @SuppressWarnings("unchecked")
    void jobHasNoPodTemplateAndAReadOnlyRootfs() throws Exception {
        Map<String, Object> root = TemplateModels.prepared(TemplateModels.job(TemplateModels.options("spark")));
        String rendered = this.renderer.renderFromTemplateAsString("job.yaml.ftl", root);

        assertThat(rendered).doesNotContain("templates-configmap").doesNotContain("pod-template")
                .doesNotContain("-sa\n");
        Map<String, Object> job = (Map<String, Object>) new Yaml(new SafeConstructor(new LoaderOptions())).load(rendered);
        Map<String, Object> spec = (Map<String, Object>) ((Map<String, Object>) ((Map<String, Object>) job.get("spec")).get("template")).get("spec");
        assertThat(spec.get("serviceAccountName")).isEqualTo("graal-runner");
        assertThat(spec.get("automountServiceAccountToken")).isEqualTo(false);

        Map<String, Object> main = ((List<Map<String, Object>>) spec.get("containers")).get(0);
        Map<String, Object> security = (Map<String, Object>) main.get("securityContext");
        assertThat(security.get("readOnlyRootFilesystem")).isEqualTo(true);
        assertThat((List<Map<String, Object>>) main.get("volumeMounts"))
                .anySatisfy(m -> assertThat(m.get("mountPath")).isEqualTo("/tmp"));
    }

    private static List<ResolvedLibrary> libraries(SparkOptions options) {
        List<ResolvedLibrary> libraries = new ArrayList<>();
        libraries.add(resolved(options.getMainLibrary(), "src/main.py"));
        for (int i = 0; i < options.getPyFiles().size(); i++) {
            libraries.add(resolved(options.getPyFiles().get(i), "src/module" + i + ".py"));
        }
        libraries.add(resolved(new FileLibrary(), "lib/extra.jar"));
        return libraries;
    }

    private static ResolvedLibrary resolved(graal.systems.system.Library library, String name) {
        ResolvedLibrary resolved = new ResolvedLibrary();
        resolved.setLibrary(library);
        resolved.setName(name);
        return resolved;
    }
}
