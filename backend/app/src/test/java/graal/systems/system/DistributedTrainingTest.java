package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.domain.EventManager;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.util.unit.DataSize;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ADR 0048 : la topologie d'un entraînement distribué, et ce que la facturation et les quotas en
 * comptent — les pods du Job indexé, tous à la taille des membres, et rien d'autre.
 */
class DistributedTrainingTest {

    private static final Map<String, InstanceType> TYPES = Map.of(
            "petit", type("petit", 1, 2), "gros", type("gros", 2, 4));

    @Test
    @DisplayName("pods par framework : TF = N, PyTorch et XGBoost = N + 1 (maître), MXNet = N + 2 (scheduler, serveur)")
    void podsPerFramework() {
        TensorflowOptions tf = new TensorflowOptions();
        tf.setNumberReplicas(2);
        assertThat(DistributedTraining.of(tf)).hasValueSatisfying(t -> {
            assertThat(t.pods()).isEqualTo(2);
            assertThat(t.port()).isEqualTo(2222);
        });
        PytorchOptions torch = new PytorchOptions();
        torch.setNumberReplicas(2);
        assertThat(DistributedTraining.of(torch).orElseThrow().pods()).isEqualTo(3);
        XgboostOptions xgb = new XgboostOptions();
        xgb.setNumberReplicas(0);
        assertThat(DistributedTraining.of(xgb).orElseThrow().pods()).as("XGBoost seul : le maître").isEqualTo(1);
        MxnetOptions mx = new MxnetOptions();
        mx.setNumberReplicas(2);
        assertThat(DistributedTraining.of(mx).orElseThrow()).satisfies(t -> {
            assertThat(t.pods()).isEqualTo(4);
            assertThat(t.workers()).isEqualTo(2);
        });
        assertThat(DistributedTraining.of(new PythonOptions())).isEmpty();
    }

    @Test
    @DisplayName("le type d'instance des membres : workers, puis maître / serveur / scheduler, puis instanceType")
    void memberInstanceType() {
        PytorchOptions torch = new PytorchOptions();
        torch.setInstanceType("petit");
        assertThat(DistributedTraining.of(torch).orElseThrow().instanceType()).isEqualTo("petit");
        torch.setMasterInstanceType("gros");
        assertThat(DistributedTraining.of(torch).orElseThrow().instanceType()).isEqualTo("gros");
        torch.setWorkerInstanceType("petit");
        assertThat(DistributedTraining.of(torch).orElseThrow().instanceType()).isEqualTo("petit");
        TensorflowOptions tf = new TensorflowOptions();
        tf.setInstanceType("petit");
        tf.setReplicaInstanceType("gros");
        assertThat(DistributedTraining.of(tf).orElseThrow().instanceType()).isEqualTo("gros");
    }

    @Test
    @DisplayName("numberReplicas borné : TF et MXNet au moins 1, PyTorch et XGBoost au moins 0, tous au plus 32")
    void replicasAreBounded() {
        TensorflowOptions tf = new TensorflowOptions();
        tf.setNumberReplicas(0);
        assertThatThrownBy(() -> DistributedTraining.of(tf)).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("number_replicas");
        PytorchOptions torch = new PytorchOptions();
        torch.setNumberReplicas(33);
        assertThatThrownBy(() -> DistributedTraining.of(torch)).isInstanceOf(IllegalArgumentException.class);
        torch.setNumberReplicas(null);
        assertThat(DistributedTraining.of(torch).orElseThrow().pods()).as("défaut du contrat : 2 workers").isEqualTo(3);
    }

    @Test
    @DisplayName("ray : local sous 2 workers (un pod, hors DistributedTraining) ; réparti dès 2 : N + 1 pods, port 6379, taille des workers")
    void rayIsDistributedFromTwoWorkers() {
        RayOptions ray = new RayOptions();
        ray.setInstanceType("petit");
        ray.setDriverInstanceType("petit");
        ray.setWorkerInstanceType("gros");
        // Le défaut du contrat (1) et l'absence de valeur : le mode local d'avant, un pod.
        assertThat(DistributedTraining.isDistributed(ray)).isFalse();
        assertThat(DistributedTraining.of(ray)).isEmpty();
        ray.setNumberWorkers(null);
        assertThat(DistributedTraining.isDistributed(ray)).isFalse();

        ray.setNumberWorkers(3);
        ray.setNumberWorkersMax(10);
        assertThat(DistributedTraining.isDistributed(ray)).isTrue();
        assertThat(DistributedTraining.of(ray).orElseThrow()).satisfies(t -> {
            assertThat(t.framework()).isEqualTo("ray");
            assertThat(t.workers()).isEqualTo(3);
            assertThat(t.pods()).as("la tête en plus des workers ; number_workers_max ignoré").isEqualTo(4);
            assertThat(t.port()).isEqualTo(6379);
            assertThat(t.instanceType()).isEqualTo("gros");
        });
        ray.setWorkerInstanceType(null);
        assertThat(DistributedTraining.of(ray).orElseThrow().instanceType()).as("à défaut des workers : la tête").isEqualTo("petit");

        ray.setNumberWorkers(33);
        assertThatThrownBy(() -> DistributedTraining.of(ray)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("number_workers must be between 2 and 32");
    }

    @Test
    @DisplayName("ray réparti : quota et facturation comptent les N + 1 pods, à la taille des workers ; local : un seul pod")
    void rayFootprintAndBilling() {
        RayOptions ray = new RayOptions();
        ray.setInstanceType("petit");
        ray.setWorkerInstanceType("gros");
        Job job = new Job();
        job.setOptions(ray);
        ray.setNumberWorkers(1);
        assertThat(RunFootprint.of(job, TYPES)).isEqualTo(new RunFootprint(1000, 2048));
        assertThat(EventManager.getInstanceTypes(job)).containsExactly(Map.entry("petit", 1));
        ray.setNumberWorkers(3);
        assertThat(RunFootprint.of(job, TYPES)).isEqualTo(new RunFootprint(4 * 2000, 4 * 4096));
        assertThat(EventManager.getInstanceTypes(job)).containsExactly(Map.entry("gros", 4));
    }

    @Test
    @DisplayName("quota et facturation : les pods du Job indexé, à la taille des membres — plus de maître compté en double")
    void footprintAndBillingCountWhatRuns() {
        PytorchOptions torch = new PytorchOptions();
        torch.setInstanceType("petit");
        torch.setMasterInstanceType("petit");
        torch.setWorkerInstanceType("gros");
        torch.setNumberReplicas(2);
        Job job = new Job();
        job.setOptions(torch);

        assertThat(RunFootprint.of(job, TYPES)).isEqualTo(new RunFootprint(3 * 2000, 3 * 4096));
        assertThat(EventManager.getInstanceTypes(job)).containsExactly(Map.entry("gros", 3));

        MxnetOptions mx = new MxnetOptions();
        mx.setInstanceType("petit");
        mx.setNumberReplicas(1);
        job.setOptions(mx);
        assertThat(RunFootprint.of(job, TYPES)).isEqualTo(new RunFootprint(3 * 1000, 3 * 2048));
        assertThat(EventManager.getInstanceTypes(job)).containsExactly(Map.entry("petit", 3));
    }

    private static InstanceType type(String id, double cpus, long gigabytes) {
        InstanceType type = new InstanceType();
        type.setId(id);
        type.setCpus(cpus);
        type.setMemory(DataSize.ofGigabytes(gigabytes));
        return type;
    }
}
