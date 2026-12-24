// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.scheduler.k8s;

import graal.systems.system.InstanceType;
import graal.systems.system.SqoopOptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.util.unit.DataSize;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Spark refuses to start under ~450 MiB of system memory: a Sqoop (Spark JDBC facade) or Hive job on an instance
 * that is too small is refused at launch, instance type named, instead of a run that fails (dev, 2026-10-24: D0, 307m).
 */
class SparkDriverMemoryFloorTest {

    private static InstanceType instance(String id, long mebibytes) {
        InstanceType type = new InstanceType();
        type.setId(id);
        type.setCpus(1);
        type.setMemory(DataSize.ofMegabytes(mebibytes));
        return type;
    }

    private static SqoopOptions sqoop(String instanceType) {
        SqoopOptions options = new SqoopOptions();
        options.setInstanceType(instanceType);
        options.setCommand("import --table conso --target-dir s3a://bkt/conso");
        return options;
    }

    @Test
    @DisplayName("Sqoop on 512 MiB: refused, type and minimum size named; on 1 GiB: driver at 60 %")
    void sqoopNeedsEnoughMemoryForSpark() {
        Map<String, InstanceType> types = Map.of("D0", instance("D0", 512), "D1", instance("D1", 1024));
        assertThatThrownBy(() -> JvmRuntimeMode.model("key", sqoop("D0"), types))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("D0").hasMessageContaining("512 MiB of heap").hasMessageContaining("854 MiB");
        assertThat(JvmRuntimeMode.model("key", sqoop("D1"), types)).containsEntry("driverMemoryMb", 614L);
    }
}
