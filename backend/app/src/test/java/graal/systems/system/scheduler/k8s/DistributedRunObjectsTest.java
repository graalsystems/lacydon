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
import graal.systems.system.Job;
import io.fabric8.kubernetes.api.model.ConfigMap;
import io.fabric8.kubernetes.api.model.ObjectMetaBuilder;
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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * TensorFlow, PyTorch, XGBoost et MXNet distribués SANS opérateur (ADR 0018, ADR 0048) : un run ne crée
 * que sa ConfigMap {@code run.sh}, son Job indexé et le Service headless de rendez-vous, possédé par le
 * Job. Ni ServiceAccount, ni RoleBinding, ni {@code TFJob}/{@code PyTorchJob}/{@code XGBoostJob}/{@code MXJob}.
 *
 * <p>L'apiserver simulé n'accepte que les créations attendues : toute autre lui arrive en 404 et fait
 * échouer l'appel.</p>
 */
class DistributedRunObjectsTest {

    private static final String NAMESPACE = "graal-run";

    private final KubernetesMockServer server = new KubernetesMockServer(false);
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

    @ParameterizedTest(name = "{0} : une seule ConfigMap avant le Job, rien d'autre")
    @CsvSource({"tensorflow, tensorflow.run.sh.yaml.ftl", "pytorch, pytorch.run.sh.yaml.ftl",
            "xgboost, xgboost.run.sh.yaml.ftl", "mxnet, mxnet.run.sh.yaml.ftl"})
    void onlyTheRunConfigMapIsCreatedBeforeTheJob(String type, String template) throws Exception {
        this.server.expect().post().withPath("/api/v1/namespaces/" + NAMESPACE + "/configmaps")
                .andReturn(201, new ConfigMap()).always();
        Job job = TemplateModels.job(TemplateModels.options(type));
        Map<String, Object> root = TemplateModels.run(job);

        KubernetesJobSchedulerAdapter.createDistributedResources(this.client, this.renderer, root, NAMESPACE,
                TemplateModels.instanceTypes(), template);

        assertThat(this.server.getRequestCount()).isEqualTo(1);
        RecordedRequest request = this.server.takeRequest();
        assertThat(request.getPath()).isEqualTo("/api/v1/namespaces/" + NAMESPACE + "/configmaps");
        ConfigMap configMap = Serialization.unmarshal(request.getUtf8Body(), ConfigMap.class);
        assertThat(configMap.getMetadata().getName()).isEqualTo("runkey-run-configmap");
        String runSh = configMap.getData().get("run.sh");
        assertThat(runSh).startsWith("#!/bin/bash")
                .contains("export GRAAL_COORDINATOR=runkey-job-0.r-runkey.graal-run.svc")
                .contains("GRAAL_INDEX=\"${JOB_COMPLETION_INDEX:-0}\"")
                .doesNotContain("kubeflow").doesNotContain("serviceaccount").doesNotContain("identity-secret");
        assertThat(root).containsKey(DistributedTrainingMode.MODEL);
    }

    @Test
    @DisplayName("le Service headless est créé APRÈS le Job, possédé par lui, sans ClusterIP, nom DNS-1035")
    void theServiceIsOwnedByTheJob() throws Exception {
        this.server.expect().post().withPath("/api/v1/namespaces/" + NAMESPACE + "/services")
                .andReturn(201, new Service()).once();
        Map<String, Object> root = TemplateModels.prepared(TemplateModels.job(TemplateModels.options("pytorch")));

        KubernetesJobSchedulerAdapter.deployDistributedService(this.client, this.renderer, root, NAMESPACE, ownerJob());

        RecordedRequest request = this.server.takeRequest();
        assertThat(request.getMethod()).isEqualTo("POST");
        Service service = Serialization.unmarshal(request.getUtf8Body(), Service.class);
        assertThat(service.getMetadata().getName()).isEqualTo("r-runkey").matches("[a-z]([-a-z0-9]{0,61}[a-z0-9])?");
        assertThat(service.getMetadata().getOwnerReferences()).singleElement().satisfies(owner -> {
            assertThat(owner.getKind()).isEqualTo("Job");
            assertThat(owner.getName()).isEqualTo("runkey-job");
            assertThat(owner.getUid()).isEqualTo("uid-du-job");
            assertThat(owner.getBlockOwnerDeletion()).isNull();
        });
        assertThat(service.getMetadata().getLabels()).containsEntry("run_id", "run-id").containsEntry("job_id", "job-id");
        assertThat(service.getSpec().getClusterIP()).isEqualTo("None");
        assertThat(service.getSpec().getPublishNotReadyAddresses()).isTrue();
        assertThat(service.getSpec().getSelector()).containsEntry(RunNetworkPolicies.RUN_LABEL, "run-id").containsEntry("pod_type", "main");
        assertThat(service.getSpec().getPorts()).singleElement().satisfies(p -> assertThat(p.getPort()).isEqualTo(29500));
        assertThat(this.server.getRequestCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("Service refusé : le Job est supprimé par son nom et l'erreur remonte (aucun pod n'attend un rendez-vous impossible)")
    void aRefusedServiceDeletesTheJob() throws Exception {
        this.server.expect().post().withPath("/api/v1/namespaces/" + NAMESPACE + "/services")
                .andReturn(403, "{\"kind\":\"Status\",\"code\":403}").once();
        this.server.expect().delete().withPath("/apis/batch/v1/namespaces/" + NAMESPACE + "/jobs/runkey-job")
                .andReturn(200, "{}").once();
        Map<String, Object> root = TemplateModels.prepared(TemplateModels.job(TemplateModels.options("tensorflow")));

        assertThatThrownBy(() -> KubernetesJobSchedulerAdapter.deployDistributedService(this.client, this.renderer, root, NAMESPACE, ownerJob()))
                .isInstanceOf(RuntimeException.class);
        List<String> calls = new ArrayList<>();
        for (int i = 0; i < this.server.getRequestCount(); i++) {
            RecordedRequest r = this.server.takeRequest();
            calls.add(r.getMethod() + " " + r.getPath());
        }
        assertThat(calls).contains("DELETE /apis/batch/v1/namespaces/" + NAMESPACE + "/jobs/runkey-job");
    }

    @ParameterizedTest(name = "{0} : Job INDEXÉ de {1} pods, à la taille des workers, rendez-vous par le Service")
    @CsvSource({"tensorflow, 2", "pytorch, 3", "xgboost, 3", "mxnet, 4"})
    @SuppressWarnings("unchecked")
    void theJobIsIndexed(String type, int pods) {
        Map<String, Object> root = TemplateModels.prepared(TemplateModels.job(TemplateModels.options(type)));
        root.remove("initContainers");
        Map<String, Object> job = yaml(this.renderer.renderFromTemplateAsString("job.yaml.ftl", root));

        Map<String, Object> spec = (Map<String, Object>) job.get("spec");
        assertThat(spec).containsEntry("completionMode", "Indexed").containsEntry("completions", pods)
                .containsEntry("parallelism", pods).containsEntry("backoffLimit", 0);
        Map<String, Object> labels = (Map<String, Object>) ((Map<String, Object>) job.get("metadata")).get("labels");
        assertThat(labels).containsEntry("type", type);
        Map<String, Object> pod = (Map<String, Object>) ((Map<String, Object>) spec.get("template")).get("spec");
        assertThat(pod).containsEntry("subdomain", "r-runkey").containsEntry("serviceAccountName", "graal-runner")
                .containsEntry("automountServiceAccountToken", false);
        Map<String, Object> main = ((List<Map<String, Object>>) pod.get("containers")).get(0);
        // Les workers sont « big » (4 CPU, 16 Go) dans TemplateModels, le maître et le scheduler « standard ».
        Map<String, Object> limits = (Map<String, Object>) ((Map<String, Object>) main.get("resources")).get("limits");
        assertThat(String.valueOf(limits.get("cpu"))).isEqualTo("4");
        assertThat(limits.get("memory")).isEqualTo("16384M");
        assertThat((Map<String, Object>) main.get("securityContext")).containsEntry("readOnlyRootFilesystem", true);
        assertThat((List<Map<String, Object>>) main.get("volumeMounts")).anySatisfy(m -> assertThat(m.get("mountPath")).isEqualTo("/dev/shm"));
        Map<String, Object> shm = ((List<Map<String, Object>>) pod.get("volumes")).stream()
                .filter(v -> "dshm".equals(v.get("name"))).findFirst().orElseThrow();
        assertThat((Map<String, Object>) shm.get("emptyDir")).containsEntry("medium", "Memory");
        assertThat(((List<Map<String, Object>>) pod.get("volumes"))).noneMatch(v -> v.containsKey("secret"));
    }

    @Test
    @DisplayName("tensorflow : TF_CONFIG construit depuis les noms du run et l'index du pod ; module en un mot inerte")
    void tensorflowBuildsTfConfig() {
        String runSh = runSh("tensorflow");
        assertThat(runSh).contains("export GRAAL_PEERS=runkey-job-0.r-runkey.graal-run.svc,runkey-job-1.r-runkey.graal-run.svc")
                .contains("\"cluster\": {\"worker\": workers}")
                .contains("\"task\": {\"type\": \"worker\", \"index\": int(os.environ[\"GRAAL_INDEX\"])}")
                .contains("export GRAAL_PORT=2222")
                .contains("python3 -m 'train' 'arg0' 'arg1' 'run-arg0'");
    }

    @Test
    @DisplayName("pytorch : torchrun statique, N + 1 nœuds, rang = index, maître = index 0")
    void pytorchUsesTorchrun() {
        assertThat(runSh("pytorch")).contains("export GRAAL_PODS=3")
                .contains("torchrun --nnodes=\"$GRAAL_PODS\" --nproc-per-node=1 --node-rank=\"$GRAAL_INDEX\"")
                .contains("--master-addr=\"$GRAAL_COORDINATOR\" --master-port=\"$GRAAL_PORT\" --max-restarts=0")
                .contains("-m 'train' 'arg0' 'arg1' 'run-arg0'")
                .contains("export GRAAL_PORT=29500");
    }

    @Test
    @DisplayName("xgboost : tracker Rabit à l'index 0 (rangs par DMLC_TASK_ID), workers qui attendent son port")
    void xgboostStartsATracker() {
        assertThat(runSh("xgboost")).contains("RabitTracker(n_workers=int(os.environ[\"GRAAL_PODS\"]), host_ip=os.environ[\"POD_IP\"]")
                .contains("sortby=\"task\"")
                .contains("export DMLC_TASK_ID=\"$GRAAL_INDEX\"")
                .contains("graal_wait_tcp \"$GRAAL_COORDINATOR\" \"$GRAAL_PORT\"")
                .contains("export GRAAL_PORT=9091");
    }

    @Test
    @DisplayName("mxnet : scheduler lié à l'IP du pod, un serveur, N workers ; le scheduler joint par son IP résolue")
    void mxnetRolesByIndex() {
        assertThat(runSh("mxnet")).contains("export GRAAL_PODS=4").contains("export GRAAL_WORKERS=2")
                .contains("export DMLC_ROLE=scheduler").contains("export DMLC_PS_ROOT_URI=\"$POD_IP\"")
                .contains("export DMLC_ROLE=server").contains("export DMLC_ROLE=worker")
                .contains("DMLC_PS_ROOT_URI=\"$(graal_resolve \"$GRAAL_COORDINATOR\")\"")
                .contains("export DMLC_NUM_WORKER=\"$GRAAL_WORKERS\"");
    }

    @Test
    @DisplayName("ray réparti : tête (--head, 0 CPU, attend N + 1 nœuds) à l'index 0, workers qui rejoignent par l'IP résolue de la tête puis la guettent")
    void rayHeadAndWorkersByIndex() {
        Map<String, Object> root = TemplateModels.prepared(TemplateModels.job(TemplateModels.options("ray-distributed")));
        String runSh = this.renderer.renderFromTemplateAsString("ray.run.sh.ftl", root);
        assertThat(runSh).contains("export GRAAL_PODS=3").contains("export GRAAL_WORKERS=2").contains("export GRAAL_PORT=6379")
                .contains("export GRAAL_PEERS=runkey-job-0.r-runkey.graal-run.svc,runkey-job-1.r-runkey.graal-run.svc,runkey-job-2.r-runkey.graal-run.svc")
                .contains("ray start --head --node-ip-address=\"$POD_IP\" --port=\"$GRAAL_PORT\"")
                .contains("--num-cpus=0")
                .contains("export RAY_ADDRESS=\"$POD_IP:$GRAAL_PORT\"")
                .contains("len(alive) >= want")
                .contains("ray start --address=\"$HEAD_IP:$GRAAL_PORT\" --node-ip-address=\"$POD_IP\"")
                .contains("HEAD_IP=\"$(graal_resolve \"$GRAAL_COORDINATOR\")\"")
                .contains("graal_wait_tcp \"$GRAAL_COORDINATOR\" \"$GRAAL_PORT\"")
                .contains("python3 -m 'pipeline.main' 'arg0' 'arg1' 'run-arg0'")
                .contains("EXIT_CODE=$?")
                // 16 Gio / 4 = 4096 Mio de /dev/shm ; magasin d'objets = 3/4.
                .contains("RAY_STORE_BYTES=" + (3072L * 1048576))
                // Pas de tête locale 127.0.0.1 dans le mode réparti.
                .doesNotContain("127.0.0.1");
    }

    @Test
    @DisplayName("ray réparti : aucune clé en double dans le Job (le label `type` n'est posé qu'une fois) — l'apiserver refuse sinon")
    @SuppressWarnings("unchecked")
    void rayJobHasNoDuplicateKeys() {
        Map<String, Object> root = TemplateModels.prepared(TemplateModels.job(TemplateModels.options("ray-distributed")));
        root.remove("initContainers");
        LoaderOptions strict = new LoaderOptions();
        strict.setAllowDuplicateKeys(false);
        String rendered = this.renderer.renderFromTemplateAsString("job.yaml.ftl", root);
        Map<String, Object> job = (Map<String, Object>) new Yaml(new SafeConstructor(strict)).load(rendered);
        assertThat(((Map<String, Object>) ((Map<String, Object>) job.get("metadata")).get("labels"))).containsEntry("type", "ray");
    }

    @Test
    @DisplayName("ray local : numberWorkers = 1 ne change rien, ni Job indexé ni Service ; le /dev/shm local est gardé")
    @SuppressWarnings("unchecked")
    void rayLocalStaysLocal() {
        Map<String, Object> root = TemplateModels.prepared(TemplateModels.job(TemplateModels.options("ray")));
        root.remove("initContainers");
        assertThat(root).doesNotContainKey(DistributedTrainingMode.MODEL);
        Map<String, Object> job = yaml(this.renderer.renderFromTemplateAsString("job.yaml.ftl", root));
        Map<String, Object> spec = (Map<String, Object>) job.get("spec");
        assertThat(spec).doesNotContainKey("completionMode").containsEntry("completions", 1);
    }

    @Test
    @DisplayName("ray réparti : Job indexé de 3 pods (tête + 2 workers), /dev/shm borné, une ConfigMap avant le Job")
    @SuppressWarnings("unchecked")
    void rayJobIsIndexed() {
        this.server.expect().post().withPath("/api/v1/namespaces/" + NAMESPACE + "/configmaps")
                .andReturn(201, new ConfigMap()).always();
        Map<String, Object> root = TemplateModels.run(TemplateModels.job(TemplateModels.options("ray-distributed")));
        KubernetesJobSchedulerAdapter.createDistributedResources(this.client, this.renderer, root, NAMESPACE,
                TemplateModels.instanceTypes(), "ray.run.sh.yaml.ftl");
        assertThat(this.server.getRequestCount()).isEqualTo(1);
        root.remove("initContainers");
        Map<String, Object> job = yaml(this.renderer.renderFromTemplateAsString("job.yaml.ftl", root));
        Map<String, Object> spec = (Map<String, Object>) job.get("spec");
        assertThat(spec).containsEntry("completionMode", "Indexed").containsEntry("completions", 3)
                .containsEntry("parallelism", 3).containsEntry("backoffLimit", 0);
        Map<String, Object> pod = (Map<String, Object>) ((Map<String, Object>) spec.get("template")).get("spec");
        assertThat(pod).containsEntry("subdomain", "r-runkey");
        assertThat(((List<Map<String, Object>>) pod.get("volumes")).stream().filter(v -> "dshm".equals(v.get("name"))).count())
                .as("un seul volume dshm : celui du mode réparti, pas aussi celui du mode local").isEqualTo(1);
    }

    @ParameterizedTest(name = "{0} : le modèle borne les cœurs et la mémoire à l'instance des membres")
    @ValueSource(strings = {"tensorflow", "pytorch", "xgboost", "mxnet"})
    void theModelUsesTheMemberInstanceType(String type) {
        Map<String, Object> model = DistributedTrainingMode.model(TemplateModels.options(type), "runkey", NAMESPACE, TemplateModels.instanceTypes());
        assertThat(model).containsEntry("service", "r-runkey").containsEntry("cpus", 4).containsEntry("nproc", 1);
        assertThat((Long) model.get("memoryMb")).isPositive();
        assertThat((Long) model.get("shmMb")).isEqualTo((Long) model.get("memoryMb") / 4);
    }

    @Test
    @DisplayName("F4.3 : un pod GPU demande les cartes de son type d'instance, sur les nœuds et avec les tolérances que DÉCLARE l'infrastructure ; torchrun lance un processus par carte")
    @SuppressWarnings("unchecked")
    void aGpuPodRequestsItsCardsOnTheDeclaredNodes() throws Exception {
        this.server.expect().post().withPath("/api/v1/namespaces/" + NAMESPACE + "/configmaps")
                .andReturn(201, new ConfigMap()).always();
        graal.systems.system.PytorchOptions options = (graal.systems.system.PytorchOptions) TemplateModels.options("pytorch");
        options.setGpu(true);
        Job job = TemplateModels.job(options);
        Map<String, graal.systems.system.InstanceType> types = TemplateModels.instanceTypes();
        types.get(TemplateModels.BIG_INSTANCE_TYPE).setGpus(2);
        graal.systems.system.Infrastructure infra = TemplateModels.infrastructure();
        infra.getMetadata().set(graal.systems.system.GpuScheduling.METADATA_KEY, Map.of("enabled", true,
                "node_selector", Map.of("nvidia.com/gpu.present", "true")));
        Map<String, Object> root = TemplateModels.run(job);
        root.put("instanceTypes", types);
        root.put(KubernetesJobSchedulerAdapter.GPU_MODEL, KubernetesJobSchedulerAdapter.gpuModel(infra, job, types));
        KubernetesJobSchedulerAdapter.createDistributedResources(this.client, this.renderer, root, NAMESPACE, types, "pytorch.run.sh.yaml.ftl");
        root.remove("initContainers");

        Map<String, Object> rendered = yaml(this.renderer.renderFromTemplateAsString("job.yaml.ftl", root));
        Map<String, Object> pod = (Map<String, Object>) ((Map<String, Object>) ((Map<String, Object>) rendered.get("spec")).get("template")).get("spec");
        assertThat((Map<String, Object>) pod.get("nodeSelector")).containsEntry("nvidia.com/gpu.present", "true");
        // La tolérance NVIDIA d'abord, puis celles que le job portait déjà (métadonnée `toleration`).
        assertThat((List<Map<String, Object>>) pod.get("tolerations")).first().satisfies(t -> assertThat(t)
                .containsEntry("key", "nvidia.com/gpu").containsEntry("operator", "Exists").containsEntry("effect", "NoSchedule"));
        Map<String, Object> main = ((List<Map<String, Object>>) pod.get("containers")).get(0);
        Map<String, Object> limits = (Map<String, Object>) ((Map<String, Object>) main.get("resources")).get("limits");
        assertThat(limits).containsEntry("nvidia.com/gpu", 2);
        assertThat(this.renderer.renderFromTemplateAsString("pytorch.run.sh.ftl", root)).contains("--nproc-per-node=2");
    }

    @Test
    @DisplayName("F4.3 : au rendu, une cible sans GPU ou un type sans carte est refusé (seconde barrière derrière JobManager)")
    void gpuModelRefusesATargetWithoutGpu() {
        graal.systems.system.PytorchOptions options = (graal.systems.system.PytorchOptions) TemplateModels.options("pytorch");
        options.setGpu(true);
        Job job = TemplateModels.job(options);
        assertThatThrownBy(() -> KubernetesJobSchedulerAdapter.gpuModel(TemplateModels.infrastructure(), job, TemplateModels.instanceTypes()))
                .hasMessageContaining("GPU_UNAVAILABLE");
        graal.systems.system.Infrastructure infra = TemplateModels.infrastructure();
        infra.getMetadata().set(graal.systems.system.GpuScheduling.METADATA_KEY, Map.of("enabled", true));
        assertThatThrownBy(() -> KubernetesJobSchedulerAdapter.gpuModel(infra, job, TemplateModels.instanceTypes()))
                .hasMessageContaining("has no GPU");
    }

    @Test
    @DisplayName("résultats d'un run distribué : lus par index croissant (MXNet : le worker 0 est l'index 2) ; mono-pod : le dernier pod")
    void resultsAreReadFromTheIndexedPodsInOrder() {
        List<io.fabric8.kubernetes.api.model.Pod> indexed = List.of(pod("p2", "2", "2026-10-10T10:00:02Z"),
                pod("p0", "0", "2026-10-10T10:00:00Z"), pod("p1", "1", "2026-10-10T10:00:01Z"));
        assertThat(RunEventWatcher.resultCandidates(indexed)).extracting(p -> p.getMetadata().getName())
                .containsExactly("p0", "p1", "p2");
        List<io.fabric8.kubernetes.api.model.Pod> single = List.of(pod("ancien", null, "2026-10-10T10:00:00Z"),
                pod("relance", null, "2026-10-10T10:05:00Z"));
        assertThat(RunEventWatcher.resultCandidates(single)).extracting(p -> p.getMetadata().getName())
                .containsExactly("relance");
    }

    private static io.fabric8.kubernetes.api.model.Pod pod(String name, String index, String created) {
        ObjectMetaBuilder meta = new ObjectMetaBuilder().withName(name).withCreationTimestamp(created);
        if (index != null) {
            meta.withAnnotations(Map.of("batch.kubernetes.io/job-completion-index", index));
        }
        return new io.fabric8.kubernetes.api.model.PodBuilder().withMetadata(meta.build()).build();
    }

    private String runSh(String type) {
        Map<String, Object> root = TemplateModels.prepared(TemplateModels.job(TemplateModels.options(type)));
        return this.renderer.renderFromTemplateAsString(type + ".run.sh.ftl", root);
    }

    private static io.fabric8.kubernetes.api.model.batch.v1.Job ownerJob() {
        return new JobBuilder().withMetadata(new ObjectMetaBuilder().withName("runkey-job").withUid("uid-du-job").build()).build();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> yaml(String text) {
        return (Map<String, Object>) new Yaml(new SafeConstructor(new LoaderOptions())).load(text);
    }
}
