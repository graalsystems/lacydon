package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class HadoopAssessTest {

    private static Job job(HadoopAssessOptions options) {
        Job job = new Job();
        job.setOptions(options);
        return job;
    }

    private static HadoopAssessOptions sources() {
        HadoopAssessOptions o = new HadoopAssessOptions();
        o.setResourceManagerConnectionId("rm-1");
        o.setOozieConnectionId(" oozie-1 ");
        o.setHdfsConnectionId("nn-1");
        o.setJobHistoryConnectionId("rm-1");
        return o;
    }

    @Test
    @DisplayName("les connexions désignées deviennent options.connections (sans doublon) : ce qu'un job y mettait est remplacé")
    void sourcesBecomeTheConnectionsOfTheRun() {
        HadoopAssessOptions o = sources();
        o.setConnections(List.of("autre"));
        HadoopAssess.normalize(job(o));
        assertThat(o.getConnections()).containsExactly("rm-1", "oozie-1", "nn-1");
    }

    @Test
    @DisplayName("refus nommés : aucune source, id hors forme, chemin relatif ou à '..', chemins sans hdfs, bornes, GPU, image")
    void refusals() {
        assertThatThrownBy(() -> HadoopAssess.normalize(job(new HadoopAssessOptions()))).hasMessageContaining("at least one source");
        HadoopAssessOptions badId = new HadoopAssessOptions();
        badId.setRangerConnectionId("a;b");
        assertThatThrownBy(() -> HadoopAssess.normalize(job(badId))).hasMessageContaining("[A-Za-z0-9-]{1,64}");
        for (String path : List.of("data", "/data/../etc", "/a\nb", "/$(x)")) {
            HadoopAssessOptions o = sources();
            o.setHdfsPaths(List.of(path));
            assertThatThrownBy(() -> HadoopAssess.normalize(job(o))).as(path).hasMessageContaining("absolute HDFS paths");
        }
        HadoopAssessOptions noHdfs = new HadoopAssessOptions();
        noHdfs.setResourceManagerConnectionId("rm-1");
        noHdfs.setHdfsPaths(List.of("/data"));
        assertThatThrownBy(() -> HadoopAssess.normalize(job(noHdfs))).hasMessageContaining("needs hdfs_connection_id");
        HadoopAssessOptions many = sources();
        many.setHdfsPaths(Collections.nCopies(21, "/data"));
        assertThatThrownBy(() -> HadoopAssess.normalize(job(many))).hasMessageContaining("at most 20");
        HadoopAssessOptions window = sources();
        window.setWindowDays(366);
        assertThatThrownBy(() -> HadoopAssess.normalize(job(window))).hasMessageContaining("window_days");
        HadoopAssessOptions max = sources();
        max.setMaxApplications(0);
        assertThatThrownBy(() -> HadoopAssess.normalize(job(max))).hasMessageContaining("max_applications");
        HadoopAssessOptions gpu = sources();
        gpu.setGpu(true);
        assertThatThrownBy(() -> HadoopAssess.normalize(job(gpu))).hasMessageContaining("GPU");
        HadoopAssessOptions image = sources();
        image.setDockerImage("registry.example.com/x/y:1");
        assertThatThrownBy(() -> HadoopAssess.normalize(job(image))).hasMessageContaining("image of the platform");
    }

    @Test
    @DisplayName("chemins HDFS ordinaires acceptés ; un autre type de job n'est pas touché")
    void acceptedPathsAndOtherTypes() {
        HadoopAssessOptions o = sources();
        o.setHdfsPaths(List.of("/", "/user/hive/warehouse", "/data/année=2026/part-0.parquet", "/a/a//b"));
        o.setWindowDays(365);
        o.setMaxApplications(10_000);
        HadoopAssess.normalize(job(o));
        PythonOptions python = new PythonOptions();
        python.setConnections(List.of("x"));
        Job other = new Job();
        other.setOptions(python);
        HadoopAssess.normalize(other);
        assertThat(python.getConnections()).containsExactly("x");
    }
}
