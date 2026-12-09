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
 * Spark refuse de démarrer sous ~450 Mio de mémoire système : un job Sqoop (façade Spark JDBC) ou Hive sur une instance
 * trop petite est refusé au lancement, type d'instance nommé, au lieu d'un run qui échoue (dev, 2026-10-24 : D0, 307m).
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
    @DisplayName("Sqoop sur 512 Mio : refusé, type et taille minimale nommés ; sur 1 Gio : driver à 60 %")
    void sqoopNeedsEnoughMemoryForSpark() {
        Map<String, InstanceType> types = Map.of("D0", instance("D0", 512), "D1", instance("D1", 1024));
        assertThatThrownBy(() -> JvmRuntimeMode.model("cle", sqoop("D0"), types))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("D0").hasMessageContaining("512 Mio de tas").hasMessageContaining("854 Mio");
        assertThat(JvmRuntimeMode.model("cle", sqoop("D1"), types)).containsEntry("driverMemoryMb", 614L);
    }
}
