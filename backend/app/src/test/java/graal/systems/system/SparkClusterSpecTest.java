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

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A run's standalone Spark cluster (ADR 0047; hive and apachesqoop since ADR 0105, lot H7): a single spec,
 * read by the scheduler, quotas and billing.
 */
class SparkClusterSpecTest {

    static InstanceType type(String id, double cpus, int gib) {
        InstanceType t = new InstanceType();
        t.setId(id);
        t.setCpus(cpus);
        t.setMemory(DataSize.ofGigabytes(gib));
        return t;
    }

    static final Map<String, InstanceType> TYPES = Map.of("s", type("s", 1, 2), "l", type("l", 4, 16));

    static HiveOptions hive(Integer executors, String executorType) {
        HiveOptions o = new HiveOptions();
        o.setLines(List.of("SELECT 1;"));
        o.setInstanceType("s");
        o.setNumberExecutors(executors);
        o.setExecutorInstanceType(executorType);
        return o;
    }

    static Job job(Options options) {
        Job job = new Job();
        job.setOptions(options);
        return job;
    }

    @Test
    @DisplayName("absent or < 2: local; ≥ 2: distributed, capped at 16, worker type defaulting to instance_type")
    void spec() {
        assertThat(SparkClusterSpec.of(hive(null, null))).isEmpty();
        assertThat(SparkClusterSpec.of(hive(1, "l"))).isEmpty();
        assertThat(SparkClusterSpec.of(hive(3, null))).contains(new SparkClusterSpec(3, "s", 3));
        assertThat(SparkClusterSpec.of(hive(40, "l"))).contains(new SparkClusterSpec(16, "l", 40));
        SqoopOptions sqoop = new SqoopOptions();
        sqoop.setNumberExecutors(2);
        assertThat(SparkClusterSpec.of(sqoop)).isPresent();
        assertThat(SparkClusterSpec.of(new PythonOptions())).isEmpty();
    }

    @Test
    @DisplayName("quotas and billing: the driver plus the workers, for spark, hive and apachesqoop")
    void footprintAndBilling() {
        assertThat(RunFootprint.of(job(hive(3, "l")), TYPES)).isEqualTo(new RunFootprint(1000 + 3 * 4000, 2048 + 3 * 16384));
        assertThat(RunFootprint.of(job(hive(null, "l")), TYPES)).isEqualTo(new RunFootprint(1000, 2048));
        SparkOptions spark = new SparkOptions();
        spark.setInstanceType("s");
        spark.setNumberExecutors(2);
        assertThat(RunFootprint.of(job(spark), TYPES)).isEqualTo(new RunFootprint(3000, 3 * 2048));
        assertThat(EventManager.getInstanceTypes(job(hive(3, "l")))).isEqualTo(Map.of("s", 1, "l", 3));
        assertThat(EventManager.getInstanceTypes(job(spark))).isEqualTo(Map.of("s", 3));
    }
}
