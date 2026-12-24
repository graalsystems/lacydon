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
 * ADR 0048: the topology of a distributed training, and what billing and quotas count from it
 * — the pods of the indexed Job, all at the members' size, and nothing else.
 */
class DistributedTrainingTest {

    private static final Map<String, InstanceType> TYPES = Map.of(
            "small", type("small", 1, 2), "large", type("large", 2, 4));

    @Test
    @DisplayName("pods per framework: TF = N, PyTorch and XGBoost = N + 1 (master), MXNet = N + 2 (scheduler, server)")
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
        assertThat(DistributedTraining.of(xgb).orElseThrow().pods()).as("XGBoost alone: the master").isEqualTo(1);
        MxnetOptions mx = new MxnetOptions();
        mx.setNumberReplicas(2);
        assertThat(DistributedTraining.of(mx).orElseThrow()).satisfies(t -> {
            assertThat(t.pods()).isEqualTo(4);
            assertThat(t.workers()).isEqualTo(2);
        });
        assertThat(DistributedTraining.of(new PythonOptions())).isEmpty();
    }

    @Test
    @DisplayName("the instance type of the members: workers, then master / server / scheduler, then instanceType")
    void memberInstanceType() {
        PytorchOptions torch = new PytorchOptions();
        torch.setInstanceType("small");
        assertThat(DistributedTraining.of(torch).orElseThrow().instanceType()).isEqualTo("small");
        torch.setMasterInstanceType("large");
        assertThat(DistributedTraining.of(torch).orElseThrow().instanceType()).isEqualTo("large");
        torch.setWorkerInstanceType("small");
        assertThat(DistributedTraining.of(torch).orElseThrow().instanceType()).isEqualTo("small");
        TensorflowOptions tf = new TensorflowOptions();
        tf.setInstanceType("small");
        tf.setReplicaInstanceType("large");
        assertThat(DistributedTraining.of(tf).orElseThrow().instanceType()).isEqualTo("large");
    }

    @Test
    @DisplayName("numberReplicas bounded: TF and MXNet at least 1, PyTorch and XGBoost at least 0, all at most 32")
    void replicasAreBounded() {
        TensorflowOptions tf = new TensorflowOptions();
        tf.setNumberReplicas(0);
        assertThatThrownBy(() -> DistributedTraining.of(tf)).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("number_replicas");
        PytorchOptions torch = new PytorchOptions();
        torch.setNumberReplicas(33);
        assertThatThrownBy(() -> DistributedTraining.of(torch)).isInstanceOf(IllegalArgumentException.class);
        torch.setNumberReplicas(null);
        assertThat(DistributedTraining.of(torch).orElseThrow().pods()).as("contract default: 2 workers").isEqualTo(3);
    }

    @Test
    @DisplayName("ray: local under 2 workers (one pod, outside DistributedTraining); distributed from 2: N + 1 pods, port 6379, worker size")
    void rayIsDistributedFromTwoWorkers() {
        RayOptions ray = new RayOptions();
        ray.setInstanceType("small");
        ray.setDriverInstanceType("small");
        ray.setWorkerInstanceType("large");
        // The contract default (1) and the absence of a value: the former local mode, one pod.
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
            assertThat(t.pods()).as("the head on top of the workers; number_workers_max ignored").isEqualTo(4);
            assertThat(t.port()).isEqualTo(6379);
            assertThat(t.instanceType()).isEqualTo("large");
        });
        ray.setWorkerInstanceType(null);
        assertThat(DistributedTraining.of(ray).orElseThrow().instanceType()).as("failing the workers: the head").isEqualTo("small");

        ray.setNumberWorkers(33);
        assertThatThrownBy(() -> DistributedTraining.of(ray)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("number_workers must be between 2 and 32");
    }

    @Test
    @DisplayName("distributed ray: quota and billing count the N + 1 pods, at the worker size; local: a single pod")
    void rayFootprintAndBilling() {
        RayOptions ray = new RayOptions();
        ray.setInstanceType("small");
        ray.setWorkerInstanceType("large");
        Job job = new Job();
        job.setOptions(ray);
        ray.setNumberWorkers(1);
        assertThat(RunFootprint.of(job, TYPES)).isEqualTo(new RunFootprint(1000, 2048));
        assertThat(EventManager.getInstanceTypes(job)).containsExactly(Map.entry("small", 1));
        ray.setNumberWorkers(3);
        assertThat(RunFootprint.of(job, TYPES)).isEqualTo(new RunFootprint(4 * 2000, 4 * 4096));
        assertThat(EventManager.getInstanceTypes(job)).containsExactly(Map.entry("large", 4));
    }

    @Test
    @DisplayName("quota and billing: the pods of the indexed Job, at the size of the members — no more master counted twice")
    void footprintAndBillingCountWhatRuns() {
        PytorchOptions torch = new PytorchOptions();
        torch.setInstanceType("small");
        torch.setMasterInstanceType("small");
        torch.setWorkerInstanceType("large");
        torch.setNumberReplicas(2);
        Job job = new Job();
        job.setOptions(torch);

        assertThat(RunFootprint.of(job, TYPES)).isEqualTo(new RunFootprint(3 * 2000, 3 * 4096));
        assertThat(EventManager.getInstanceTypes(job)).containsExactly(Map.entry("large", 3));

        MxnetOptions mx = new MxnetOptions();
        mx.setInstanceType("small");
        mx.setNumberReplicas(1);
        job.setOptions(mx);
        assertThat(RunFootprint.of(job, TYPES)).isEqualTo(new RunFootprint(3 * 1000, 3 * 2048));
        assertThat(EventManager.getInstanceTypes(job)).containsExactly(Map.entry("small", 3));
    }

    private static InstanceType type(String id, double cpus, long gigabytes) {
        InstanceType type = new InstanceType();
        type.setId(id);
        type.setCpus(cpus);
        type.setMemory(DataSize.ofGigabytes(gigabytes));
        return type;
    }
}
