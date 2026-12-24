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
import graal.systems.system.BeamOptions;
import graal.systems.system.FileLibrary;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * §3.22 (2026-11-09): the language of a {@code beam} job, validated on write ({@link JobManager#checkJvmFamily}).
 * Each refusal is an explicit {@link InternalException}, rendered as 400 by the single handler.
 */
class BeamPythonValidationTest {

    private static BeamOptions python() {
        BeamOptions beam = new BeamOptions();
        beam.setLanguage("python");
        beam.setInstanceType("s");
        beam.setFile("pipelines/count.py");
        return beam;
    }

    @Test
    @DisplayName("python: file OR module is enough, without main_library; DirectRunner and FlinkRunner")
    void aPythonPipelineNeedsNoJar() {
        assertThatCode(() -> JobManager.checkJvmFamily(DistributedHiveSqoopValidationTest.TYPES, python())).doesNotThrowAnyException();
        BeamOptions module = python();
        module.setFile(null);
        module.setModule("pipelines.count");
        module.setRunner("flink");
        module.setNumberTaskManagers(2);
        assertThatCode(() -> JobManager.checkJvmFamily(DistributedHiveSqoopValidationTest.TYPES, module)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("python: neither file nor module, or both → explicit 400")
    void pythonNeedsExactlyOneEntryPoint() {
        BeamOptions none = python();
        none.setFile(" ");
        assertThatThrownBy(() -> JobManager.checkJvmFamily(DistributedHiveSqoopValidationTest.TYPES, none))
                .isInstanceOf(InternalException.class).hasMessageContaining("file (ou module)");
        BeamOptions both = python();
        both.setModule("pipelines.count");
        assertThatThrownBy(() -> JobManager.checkJvmFamily(DistributedHiveSqoopValidationTest.TYPES, both))
                .isInstanceOf(InternalException.class).hasMessageContaining("not both");
    }

    @Test
    @DisplayName("python: spark runner refused (absent from the images), unknown language refused")
    void sparkRunnerAndUnknownLanguageAreRefused() {
        BeamOptions spark = python();
        spark.setRunner("spark");
        assertThatThrownBy(() -> JobManager.checkJvmFamily(DistributedHiveSqoopValidationTest.TYPES, spark))
                .isInstanceOf(InternalException.class).hasMessageContaining("runner");
        BeamOptions go = python();
        go.setLanguage("go");
        assertThatThrownBy(() -> JobManager.checkJvmFamily(DistributedHiveSqoopValidationTest.TYPES, go))
                .isInstanceOf(InternalException.class).hasMessageContaining("language");
    }

    @Test
    @DisplayName("python: jar, class and -D refused; module and file with a closed shape")
    void javaFieldsAndOddPathsAreRefused() {
        BeamOptions jar = python();
        jar.setMainLibrary(new FileLibrary());
        assertThatThrownBy(() -> JobManager.checkJvmFamily(DistributedHiveSqoopValidationTest.TYPES, jar))
                .isInstanceOf(InternalException.class).hasMessageContaining("main_library");
        BeamOptions props = python();
        props.setProperties(Map.of("a", "b"));
        assertThatThrownBy(() -> JobManager.checkJvmFamily(DistributedHiveSqoopValidationTest.TYPES, props))
                .isInstanceOf(InternalException.class).hasMessageContaining("properties");
        BeamOptions module = python();
        module.setFile(null);
        module.setModule("pipelines.m$(id)");
        assertThatThrownBy(() -> JobManager.checkJvmFamily(DistributedHiveSqoopValidationTest.TYPES, module))
                .isInstanceOf(InternalException.class).hasMessageContaining("module");
        for (String path : new String[]{"/etc/passwd", "../secrets/x.py", "a/../../b.py"}) {
            BeamOptions file = python();
            file.setFile(path);
            assertThatThrownBy(() -> JobManager.checkJvmFamily(DistributedHiveSqoopValidationTest.TYPES, file))
                    .isInstanceOf(InternalException.class).hasMessageContaining("file");
        }
    }

    @Test
    @DisplayName("java (default): main_library still required; file and module refused")
    void javaStaysAsBefore() {
        BeamOptions java = new BeamOptions();
        java.setInstanceType("s");
        assertThatThrownBy(() -> JobManager.checkJvmFamily(DistributedHiveSqoopValidationTest.TYPES, java))
                .isInstanceOf(InternalException.class).hasMessageContaining("main_library");
        java.setMainLibrary(new FileLibrary());
        assertThatCode(() -> JobManager.checkJvmFamily(DistributedHiveSqoopValidationTest.TYPES, java)).doesNotThrowAnyException();
        java.setFile("pipeline.py");
        assertThatThrownBy(() -> JobManager.checkJvmFamily(DistributedHiveSqoopValidationTest.TYPES, java))
                .isInstanceOf(InternalException.class).hasMessageContaining("language: python");
    }
}
