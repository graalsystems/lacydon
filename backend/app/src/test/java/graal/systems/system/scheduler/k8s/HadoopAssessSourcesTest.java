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
import graal.systems.system.HadoopAssess;
import graal.systems.system.HadoopAssessOptions;
import graal.systems.system.Job;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class HadoopAssessSourcesTest {

    static DataConnection http(String id, String baseUrl, String auth) {
        DataConnection c = new DataConnection();
        c.setId(id);
        c.setType(DataConnection.HTTP);
        c.setBaseUrl(baseUrl);
        c.setAuthType(auth);
        if (auth != null && !"none".equals(auth)) {
            c.setSecretId("secret-" + id);
        }
        return c;
    }

    static DataConnection hdfs(String id, boolean kerberos) {
        DataConnection c = new DataConnection();
        c.setId(id);
        c.setType(DataConnection.HDFS);
        c.setHost("NN.Example.com ");
        if (kerberos) {
            c.setKerberosPrincipal("graal-svc@EXAMPLE.COM");
            c.setKerberosKdcs(List.of("kdc.example.com"));
            c.setSecretId("keytab");
        } else {
            c.setUsername("hdfs");
        }
        return c;
    }

    static Map<String, DataConnection> byId(DataConnection... connections) {
        return Stream.of(connections).collect(Collectors.toMap(DataConnection::getId, Function.identity()));
    }

    static HadoopAssessOptions options() {
        HadoopAssessOptions o = new HadoopAssessOptions();
        o.setResourceManagerConnectionId("rm");
        o.setOozieConnectionId("oozie");
        o.setHdfsConnectionId("nn");
        o.setHdfsPaths(List.of("/data"));
        Job job = new Job();
        job.setOptions(o);
        HadoopAssess.normalize(job);
        return o;
    }

    @Test
    @DisplayName("la configuration : URL des sources (sans / final), WebHDFS de la connexion hdfs avec son utilisateur, défauts posés, aucun secret")
    @SuppressWarnings("unchecked")
    void config() {
        Map<String, Object> config = HadoopAssessSources.build(options(), byId(http("rm", "http://rm.corp.example:8088/", "none"),
                http("oozie", "https://oozie.corp.example:11443", null), hdfs("nn", false)), "p");
        assertThat(config).containsEntry("kerberos", false).containsEntry("window_days", 30).containsEntry("max_applications", 1000)
                .containsEntry("hdfs_paths", List.of("/data"));
        Map<String, Object> sources = (Map<String, Object>) config.get("sources");
        assertThat(sources).containsOnlyKeys("resource_manager", "oozie", "webhdfs");
        assertThat(sources.get("resource_manager")).isEqualTo(Map.of("url", "http://rm.corp.example:8088"));
        assertThat(sources.get("webhdfs")).isEqualTo(Map.of("url", "http://nn.example.com:9870", "user", "hdfs"));
        assertThat(HadoopAssessSources.json(config)).doesNotContain("secret").startsWith("{\"kerberos\":false,");
    }

    @Test
    @DisplayName("Kerberos : la connexion hdfs kerbérisée donne le ticket du run, sans utilisateur simple")
    @SuppressWarnings("unchecked")
    void kerberos() {
        Map<String, Object> config = HadoopAssessSources.build(options(), byId(http("rm", "http://rm.corp.example:8088", "none"),
                http("oozie", "http://oozie.corp.example:11000", "none"), hdfs("nn", true)), "p");
        assertThat(config).containsEntry("kerberos", true);
        assertThat(((Map<String, Object>) config.get("sources")).get("webhdfs")).isEqualTo(Map.of("url", "http://nn.example.com:9870"));
        assertThat(HadoopAssessSources.json(config)).doesNotContain("keytab").doesNotContain("graal-svc");
    }

    @Test
    @DisplayName("refus nommés : mauvais type, source authentifiée par jeton ou mot de passe, connexion inconnue ou hors options.connections")
    void refusals() {
        assertThatThrownBy(() -> HadoopAssessSources.build(options(), byId(hdfs("rm", false), http("oozie", "http://o:1", "none"),
                hdfs("nn", false)), "p")).hasMessageContaining("resource_manager").hasMessageContaining("must be an http connection");
        assertThatThrownBy(() -> HadoopAssessSources.build(options(), byId(http("rm", "http://rm:8088", "basic"),
                http("oozie", "http://o:1", "none"), hdfs("nn", false)), "p")).hasMessageContaining("not by basic");
        assertThatThrownBy(() -> HadoopAssessSources.build(options(), byId(http("rm", "http://rm:8088", "none"), hdfs("nn", false)), "p"))
                .hasMessageContaining("oozie").hasMessageContaining("not a data connection of project p");
        HadoopAssessOptions notCited = options();
        notCited.setConnections(List.of("rm", "oozie"));
        assertThatThrownBy(() -> HadoopAssessSources.build(notCited, byId(http("rm", "http://rm:8088", "none"),
                http("oozie", "http://o:1", "none"), hdfs("nn", false)), "p")).hasMessageContaining("not in options.connections");
    }
}
