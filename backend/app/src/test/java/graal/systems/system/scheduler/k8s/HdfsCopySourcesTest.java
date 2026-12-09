package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.DataConnection;
import graal.systems.system.HdfsCopy;
import graal.systems.system.HdfsCopyOptions;
import graal.systems.system.Job;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class HdfsCopySourcesTest {

    static HdfsCopyOptions options() {
        HdfsCopyOptions o = new HdfsCopyOptions();
        o.setHdfsConnectionId("nn");
        o.setSources(List.of("/data/raw"));
        o.setTarget("s3a://lac-projet/hdfs");
        Job job = new Job();
        job.setOptions(o);
        HdfsCopy.normalize(job);
        return o;
    }

    @Test
    @DisplayName("authentification simple : namenode RPC (8020 par défaut), utilisateur, couples complets, défauts")
    @SuppressWarnings("unchecked")
    void simple() {
        Map<String, Object> model = HdfsCopySources.build(options(),
                Map.of("nn", HadoopAssessSourcesTest.hdfs("nn", false)), "p");
        assertThat(model).containsEntry("user", "hdfs").containsEntry("overwrite", false).containsEntry("verify", true)
                .doesNotContainKey("maps").containsEntry("conf", Map.of());
        assertThat((List<Map<String, String>>) model.get("pairs")).containsExactly(
                Map.of("source", "hdfs://nn.example.com:8020/data/raw", "destination", "s3a://lac-projet/hdfs/raw"));
    }

    @Test
    @DisplayName("Kerberos : configuration du client (authentification, principal du namenode), pas d'utilisateur simple")
    void kerberos() {
        DataConnection c = HadoopAssessSourcesTest.hdfs("nn", true);
        c.setRpcPort(8021);
        HdfsCopyOptions o = options();
        o.setOverwrite(true);
        o.setVerify(false);
        o.setMaxMaps(4);
        Map<String, Object> model = HdfsCopySources.build(o, Map.of("nn", c), "p");
        assertThat(model).doesNotContainKey("user").containsEntry("overwrite", true).containsEntry("verify", false).containsEntry("maps", 4)
                .containsEntry("conf", Map.of("hadoop.security.authentication", "kerberos",
                        "dfs.namenode.kerberos.principal", "nn/_HOST@EXAMPLE.COM"));
        assertThat(model.get("pairs").toString()).contains("hdfs://nn.example.com:8021/data/raw");
    }

    @Test
    @DisplayName("refus nommés : connexion inconnue, d'un autre type, hors options.connections")
    void refusals() {
        assertThatThrownBy(() -> HdfsCopySources.build(options(), Map.of(), "p")).hasMessageContaining("not a data connection of project p");
        assertThatThrownBy(() -> HdfsCopySources.build(options(), Map.of("nn",
                HadoopAssessSourcesTest.http("nn", "http://x:1", "none")), "p")).hasMessageContaining("must be an hdfs connection");
        HdfsCopyOptions o = options();
        o.setConnections(List.of("autre"));
        assertThatThrownBy(() -> HdfsCopySources.build(o, Map.of("nn", HadoopAssessSourcesTest.hdfs("nn", false)), "p"))
                .hasMessageContaining("not in options.connections");
    }
}
