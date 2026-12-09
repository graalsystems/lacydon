package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.InternalException;
import graal.systems.core.Metadata;
import graal.systems.system.domain.EventManager;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.util.unit.DataSize;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Lot L05 : l'ordonnancement GPU (F4.3) lu dans la configuration de la cible, et le type d'instance
 * choisi au lancement (F4.2), appliqué partout de la même façon.
 */
class GpuAndRunInstanceTypeTest {

    private static final Map<String, InstanceType> CATALOGUE = Map.of(
            "cpu", type("cpu", 2, 4, 0), "gpu", type("gpu", 4, 16, 1), "gpu2", type("gpu2", 8, 32, 2));

    @Test
    @DisplayName("GPU : sans metadata.gpu.enabled, aucune carte connue ; avec, ressource et tolérance NVIDIA par défaut")
    void gpuSchedulingIsReadFromTheTarget() {
        assertThat(GpuScheduling.of(infrastructure(null))).isEmpty();
        assertThat(GpuScheduling.of(infrastructure(Map.of("enabled", false)))).isEmpty();
        GpuScheduling gpu = GpuScheduling.of(infrastructure(Map.of("enabled", true))).orElseThrow();
        assertThat(gpu.resource()).isEqualTo("nvidia.com/gpu");
        assertThat(gpu.nodeSelector()).isEmpty();
        assertThat(gpu.tolerations()).containsExactly(Map.of("key", "nvidia.com/gpu", "operator", "Exists", "effect", "NoSchedule"));

        GpuScheduling custom = GpuScheduling.of(infrastructure(Map.of("enabled", "true", "resource", "amd.com/gpu",
                "node_selector", Map.of("accelerator", "mi300"),
                "tolerations", List.of(Map.of("key", "dedie", "operator", "Equal", "value", "gpu", "effect", "NoExecute"))))).orElseThrow();
        assertThat(custom.resource()).isEqualTo("amd.com/gpu");
        assertThat(custom.nodeSelector()).containsExactly(Map.entry("accelerator", "mi300"));
        assertThat(custom.tolerations()).singleElement().satisfies(t -> assertThat(t)
                .containsEntry("key", "dedie").containsEntry("value", "gpu").containsEntry("effect", "NoExecute"));
    }

    @Test
    @DisplayName("GPU : une configuration qui injecterait autre chose qu'un nom de ressource ou un label est refusée")
    void gpuSchedulingRefusesHostileValues() {
        assertThatThrownBy(() -> GpuScheduling.of(infrastructure(Map.of("enabled", true, "resource", "nvidia.com/gpu\n  privileged: true"))))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> GpuScheduling.of(infrastructure(Map.of("enabled", true, "node_selector", Map.of("a b", "x")))))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> GpuScheduling.of(infrastructure(Map.of("enabled", true,
                "tolerations", List.of(Map.of("operator", "Gt", "effect", "NoSchedule"))))))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("lancement GPU : cible sans GPU → 400 GPU_UNAVAILABLE (pas un 501, pas un pod Pending) ; type sans carte → 400")
    void gpuLaunchIsRefusedCleanly() {
        Job job = job(gpuTorch("gpu"));
        RuntimeException noNode = RunLaunchChecks.refusal(new JobRun(), infrastructure(null), job, CATALOGUE);
        assertThat(noNode).isInstanceOf(InternalException.class).hasMessageContaining("GPU_UNAVAILABLE");

        assertThat(RunLaunchChecks.refusal(new JobRun(), infrastructure(Map.of("enabled", true)), job, CATALOGUE)).isNull();

        Job cpuPod = job(gpuTorch("cpu"));
        assertThat(RunLaunchChecks.refusal(new JobRun(), infrastructure(Map.of("enabled", true)), cpuPod, CATALOGUE))
                .hasMessageContaining("has no GPU");
    }

    @Test
    @DisplayName("type choisi au lancement : inconnu → 404 nommé, hors liste de la cible → 400, sans carte pour un job GPU → 400")
    void chosenInstanceTypeIsChecked() {
        Infrastructure infra = infrastructure(Map.of("enabled", true));
        infra.setAllowedInstanceTypes(List.of("cpu", "gpu"));
        JobRun run = new JobRun();
        run.setInstanceType("inconnu");
        assertThat(RunInstanceType.refusal(run.getInstanceType(), CATALOGUE, infra, job(new PythonOptions()))).hasMessageContaining("INSTANCE_TYPE_NOT_FOUND");
        assertThat(RunInstanceType.refusal("gpu2", CATALOGUE, infra, job(new PythonOptions()))).hasMessageContaining("INSTANCE_TYPE_NOT_ALLOWED");
        assertThat(RunInstanceType.refusal("cpu", CATALOGUE, infra, job(gpuTorch("gpu")))).hasMessageContaining("has no GPU");
        assertThat(RunInstanceType.refusal("gpu", CATALOGUE, infra, job(gpuTorch("cpu")))).isNull();
        assertThat(RunInstanceType.refusal(null, CATALOGUE, infra, job(new PythonOptions()))).isNull();
    }

    @Test
    @DisplayName("type choisi au lancement : il remplace ceux du job et des membres, pour le quota comme pour la facture")
    void chosenInstanceTypeAppliesEverywhere() {
        PytorchOptions torch = new PytorchOptions();
        torch.setInstanceType("cpu");
        torch.setMasterInstanceType("cpu");
        torch.setWorkerInstanceType("cpu");
        torch.setNumberReplicas(1);
        JobRun run = new JobRun();
        run.setInstanceType("gpu");

        Job job = RunInstanceType.applyTo(job(torch), run);
        assertThat(torch.getInstanceType()).isEqualTo("gpu");
        assertThat(torch.getWorkerInstanceType()).isEqualTo("gpu");
        assertThat(torch.getMasterInstanceType()).isEqualTo("gpu");
        assertThat(RunFootprint.of(job, CATALOGUE)).isEqualTo(new RunFootprint(2 * 4000, 2 * 16384));
        assertThat(EventManager.getInstanceTypes(job)).containsExactly(Map.entry("gpu", 2));

        SparkOptions spark = new SparkOptions();
        spark.setInstanceType("cpu");
        RunInstanceType.applyTo(job(spark), run);
        assertThat(spark.getInstanceType()).isEqualTo("gpu");
        assertThat(spark.getDriverInstanceType()).isEqualTo("gpu");

        PythonOptions untouched = new PythonOptions();
        untouched.setInstanceType("cpu");
        RunInstanceType.applyTo(job(untouched), new JobRun());
        assertThat(untouched.getInstanceType()).as("sans choix : rien ne change").isEqualTo("cpu");
    }

    @Test
    @DisplayName("seuls TensorFlow, PyTorch et XGBoost savent se servir d'une carte ; le type du pod est celui des membres")
    void gpuCapableTypes() {
        assertThat(GpuScheduling.supportsGpu(new TensorflowOptions())).isTrue();
        assertThat(GpuScheduling.supportsGpu(new XgboostOptions())).isTrue();
        assertThat(GpuScheduling.supportsGpu(new MxnetOptions())).isFalse();
        assertThat(GpuScheduling.supportsGpu(new PythonOptions())).isFalse();
        assertThat(GpuScheduling.podInstanceType(gpuTorch("gpu"))).isEqualTo("gpu");
    }

    private static PytorchOptions gpuTorch(String workers) {
        PytorchOptions torch = new PytorchOptions();
        torch.setGpu(true);
        torch.setInstanceType("cpu");
        torch.setWorkerInstanceType(workers);
        torch.setNumberReplicas(1);
        return torch;
    }

    private static Infrastructure infrastructure(Map<String, Object> gpu) {
        Infrastructure infrastructure = new Infrastructure();
        infrastructure.setId("infra");
        Metadata metadata = new Metadata();
        if (gpu != null) {
            metadata.set(GpuScheduling.METADATA_KEY, gpu);
        }
        infrastructure.setMetadata(metadata);
        return infrastructure;
    }

    private static Job job(Options options) {
        Job job = new Job();
        job.setId("job");
        job.setOptions(options);
        return job;
    }

    private static InstanceType type(String id, double cpus, long gigabytes, int gpus) {
        InstanceType type = new InstanceType();
        type.setId(id);
        type.setCpus(cpus);
        type.setMemory(DataSize.ofGigabytes(gigabytes));
        type.setGpus(gpus);
        return type;
    }
}
