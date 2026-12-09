package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.InternalException;
import graal.systems.system.HiveOptions;
import graal.systems.system.InstanceType;
import graal.systems.system.SqoopOptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.util.unit.DataSize;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** ADR 0105, lot H7 : hive et apachesqoop distribués, validés à l'écriture ({@link JobManager#checkJvmFamily}). */
class DistributedHiveSqoopValidationTest {

    static final Map<String, InstanceType> TYPES;

    static {
        InstanceType s = new InstanceType();
        s.setId("s");
        s.setCpus(1);
        s.setMemory(DataSize.ofGigabytes(2));
        TYPES = Map.of("s", s);
    }

    @Test
    @DisplayName("Sqoop distribué : import --hive-import seulement (les workers n'ont pas les clés du bucket)")
    void distributedSqoop() {
        SqoopOptions sqoop = new SqoopOptions();
        sqoop.setNumberExecutors(4);
        sqoop.setInstanceType("s");
        sqoop.setPasswordEnv("PW");
        sqoop.setCommand("import --connect jdbc:postgresql://h/d --table t --target-dir s3a://lac/t");
        assertThatThrownBy(() -> JobManager.checkJvmFamily(TYPES, sqoop)).isInstanceOf(InternalException.class)
                .hasMessageContaining("--hive-import");
        sqoop.setCommand("export --connect jdbc:postgresql://h/d --table t --export-dir s3a://lac/t");
        assertThatThrownBy(() -> JobManager.checkJvmFamily(TYPES, sqoop)).hasMessageContaining("--hive-import");
        sqoop.setCommand("import --connect jdbc:postgresql://h/d --table t --hive-import --hive-table lac.t -m 4");
        JobManager.checkJvmFamily(TYPES, sqoop);
        sqoop.setExecutorInstanceType("inconnu");
        assertThatThrownBy(() -> JobManager.checkJvmFamily(TYPES, sqoop)).hasMessageContaining("inconnu");
        // local (sans number_executors) : un répertoire s3a:// reste permis, comme avant
        sqoop.setNumberExecutors(null);
        sqoop.setExecutorInstanceType(null);
        sqoop.setCommand("import --connect jdbc:postgresql://h/d --table t --target-dir s3a://lac/t");
        JobManager.checkJvmFamily(TYPES, sqoop);
    }

    @Test
    @DisplayName("Hive distribué : type des workers connu")
    void distributedHive() {
        HiveOptions hive = new HiveOptions();
        hive.setLines(List.of("SELECT 1;"));
        hive.setNumberExecutors(3);
        hive.setExecutorInstanceType("s");
        JobManager.checkJvmFamily(TYPES, hive);
        hive.setExecutorInstanceType("inconnu");
        assertThatThrownBy(() -> JobManager.checkJvmFamily(TYPES, hive)).hasMessageContaining("inconnu");
    }
}
