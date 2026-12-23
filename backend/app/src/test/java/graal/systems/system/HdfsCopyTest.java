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
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class HdfsCopyTest {

    static HdfsCopyOptions options() {
        HdfsCopyOptions o = new HdfsCopyOptions();
        o.setHdfsConnectionId("nn-1");
        o.setSources(List.of("/data/raw/", "/user/hive/warehouse/ventes.db"));
        o.setTarget("s3a://lac-project/hdfs/");
        return o;
    }

    private static Job job(HdfsCopyOptions o) {
        Job job = new Job();
        job.setOptions(o);
        return job;
    }

    @Test
    @DisplayName("each directory goes under <target>/<its name>; the connection becomes options.connections; the bucket is read")
    void planAndConnections() {
        HdfsCopyOptions o = options();
        o.setConnections(List.of("other"));
        HdfsCopy.normalize(job(o));
        assertThat(o.getConnections()).containsExactly("nn-1");
        assertThat(HdfsCopy.plan(o)).containsExactly(
                Map.of("source", "/data/raw", "destination", "s3a://lac-project/hdfs/raw"),
                Map.of("source", "/user/hive/warehouse/ventes.db", "destination", "s3a://lac-project/hdfs/ventes.db"));
        assertThat(HdfsCopy.bucket("s3a://lac-project/hdfs")).isEqualTo("lac-project");
        assertThat(HdfsCopy.bucket("s3a://Lac/x")).isNull();
        o.setTarget("s3a://lac-project");
        assertThat(HdfsCopy.plan(o).getFirst()).containsEntry("destination", "s3a://lac-project/raw");
    }

    @Test
    @DisplayName("explicit refusals: connection, sources (empty, root, relative, '..', injection, same name, too many), target, bounds, GPU, image")
    void refusals() {
        HdfsCopyOptions noConnection = options();
        noConnection.setHdfsConnectionId("a;b");
        assertThatThrownBy(() -> HdfsCopy.normalize(job(noConnection))).hasMessageContaining("hdfs_connection_id");
        for (List<String> sources : List.of(List.<String>of(), List.of("/"), List.of("data"), List.of("/data/../etc"),
                List.of("/a/$(x)"), List.of("/a/./b"), Collections.nCopies(51, "/x"))) {
            HdfsCopyOptions o = options();
            o.setSources(sources);
            assertThatThrownBy(() -> HdfsCopy.normalize(job(o))).as(sources.toString()).hasMessageContaining("sources");
        }
        HdfsCopyOptions twins = options();
        twins.setSources(List.of("/a/raw", "/b/raw"));
        assertThatThrownBy(() -> HdfsCopy.normalize(job(twins))).hasMessageContaining("same place");
        for (String target : new String[]{"s3://lac/x", "s3a://Lac/x", "s3a://lac/../x", "s3a://lac/x'y", "hdfs://nn/x"}) {
            HdfsCopyOptions o = options();
            o.setTarget(target);
            assertThatThrownBy(() -> HdfsCopy.normalize(job(o))).as(target).hasMessageContaining("target");
        }
        HdfsCopyOptions maps = options();
        maps.setMaxMaps(65);
        assertThatThrownBy(() -> HdfsCopy.normalize(job(maps))).hasMessageContaining("max_maps");
        HdfsCopyOptions gpu = options();
        gpu.setGpu(true);
        assertThatThrownBy(() -> HdfsCopy.normalize(job(gpu))).hasMessageContaining("GPU");
        HdfsCopyOptions image = options();
        image.setDockerImage("registry.example.com/x/y:1");
        assertThatThrownBy(() -> HdfsCopy.normalize(job(image))).hasMessageContaining("image of the platform");
    }
}
