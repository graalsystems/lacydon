package graal.systems.system.yarn;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Metadata;
import graal.systems.system.Bridge;
import graal.systems.system.YarnHdfsMounts;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ADR 0105, lot H12: the hdfs:// mount table of a yarn bridge, tested by the compatibility test bench (a wordcount
 * that reads hdfs://nn/data without a namenode, Hadoop client 3.4.3): validated shape, rendered towards the bridge's
 * bucket only.
 */
class YarnHdfsMountsTest {

    private static Bridge bridge(String mounts) {
        Bridge bridge = new Bridge();
        bridge.setType("yarn");
        Metadata m = new Metadata();
        m.any().put("bucket", "data-hadoop");
        m.any().put("s3_endpoint", "http://s3.internal:8333");
        if (mounts != null) {
            m.any().put(YarnHdfsMounts.KEY, mounts);
        }
        bridge.setMetadata(m);
        return bridge;
    }

    @Test
    @DisplayName("mounts rendered as ViewFileSystemOverloadScheme to the bridge bucket; absent: nothing rendered")
    void rendered() {
        YarnBridgeSettings settings = new YarnBridgeSettings("yarn.graal.local:8032", 10020, 3600, "img", 600);
        Map<String, String> files = YarnClientConfig.render(bridge(" nn/data=hdfs/data , NN-2.corp/warehouse/x= "), settings, null,
                "tenant-a", Instant.now());
        assertThat(files.get("core-site.xml"))
                .contains("<name>fs.hdfs.impl</name><value>org.apache.hadoop.fs.viewfs.ViewFileSystemOverloadScheme</value>")
                .contains("<name>fs.viewfs.mounttable.nn.link./data</name><value>s3a://data-hadoop/hdfs/data</value>")
                .contains("<name>fs.viewfs.mounttable.nn-2.corp.link./warehouse/x</name><value>s3a://data-hadoop</value>");
        assertThat(YarnClientConfig.render(bridge(null), settings, null, "tenant-a", Instant.now()).get("core-site.xml"))
                .doesNotContain("fs.hdfs.impl").doesNotContain("mounttable");
        assertThat(YarnClientConfig.render(bridge("nn/data=../other"), settings, null, "tenant-a", Instant.now()).get("core-site.xml"))
                .doesNotContain("mounttable");
    }

    @Test
    @DisplayName("malformed: refused and named (port, relative path, '..', other bucket, duplicate, more than 16)")
    void refused() {
        assertThat(YarnHdfsMounts.parse("")).isEmpty();
        assertThat(YarnHdfsMounts.parse("nn/a=b")).containsExactly(new YarnHdfsMounts.Mount("nn", "/a", "b"));
        for (String bad : List.of("nn:8020/data=x", "nn=data", "/data=x", "nn/data", "nn/../etc=x", "nn/data=../x",
                "nn/data=/x", "nn/data=s3a://other/x", "nn/da ta=x", "nn/a=x,nn/a=y")) {
            assertThatThrownBy(() -> YarnHdfsMounts.parse(bad)).as(bad).isInstanceOf(IllegalArgumentException.class)
                    .hasMessageStartingWith("hdfs_mounts");
        }
        String many = String.join(",", java.util.stream.IntStream.range(0, 17).mapToObj(i -> "nn/p" + i + "=x").toList());
        assertThatThrownBy(() -> YarnHdfsMounts.parse(many)).hasMessageContaining("16 at most");
    }
}
