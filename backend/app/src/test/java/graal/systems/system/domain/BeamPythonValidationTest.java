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
 * §3.22 (2026-11-09) : le langage d'un job {@code beam}, validé à l'écriture ({@link JobManager#checkJvmFamily}).
 * Chaque refus est une {@link InternalException} nommée, rendue en 400 par le gestionnaire unique.
 */
class BeamPythonValidationTest {

    private static BeamOptions python() {
        BeamOptions beam = new BeamOptions();
        beam.setLanguage("python");
        beam.setInstanceType("s");
        beam.setFile("pipelines/comptage.py");
        return beam;
    }

    @Test
    @DisplayName("python : file OU module suffit, sans main_library ; DirectRunner et FlinkRunner")
    void aPythonPipelineNeedsNoJar() {
        assertThatCode(() -> JobManager.checkJvmFamily(DistributedHiveSqoopValidationTest.TYPES, python())).doesNotThrowAnyException();
        BeamOptions module = python();
        module.setFile(null);
        module.setModule("pipelines.comptage");
        module.setRunner("flink");
        module.setNumberTaskManagers(2);
        assertThatCode(() -> JobManager.checkJvmFamily(DistributedHiveSqoopValidationTest.TYPES, module)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("python : ni file ni module, ou les deux → 400 nommé")
    void pythonNeedsExactlyOneEntryPoint() {
        BeamOptions none = python();
        none.setFile(" ");
        assertThatThrownBy(() -> JobManager.checkJvmFamily(DistributedHiveSqoopValidationTest.TYPES, none))
                .isInstanceOf(InternalException.class).hasMessageContaining("file (ou module)");
        BeamOptions both = python();
        both.setModule("pipelines.comptage");
        assertThatThrownBy(() -> JobManager.checkJvmFamily(DistributedHiveSqoopValidationTest.TYPES, both))
                .isInstanceOf(InternalException.class).hasMessageContaining("pas les deux");
    }

    @Test
    @DisplayName("python : runner spark refusé (absent des images), langage inconnu refusé")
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
    @DisplayName("python : jar, classe et -D refusés ; module et fichier à forme fermée")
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
    @DisplayName("java (défaut) : main_library toujours exigé ; file et module refusés")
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
