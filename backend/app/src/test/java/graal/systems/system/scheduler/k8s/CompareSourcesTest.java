package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.CompareOptions;
import graal.systems.system.DataConnection;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Le modèle d'un run {@code compare} (ADR 0105, lot H8) : conf du métastore du client et plan, sans secret. */
class CompareSourcesTest {

    private static DataConnection metastore() {
        DataConnection c = new DataConnection();
        c.setId("hms");
        c.setType(DataConnection.HIVE_METASTORE);
        c.setHost("hms.corp.example");
        return c;
    }

    private static CompareOptions options() {
        CompareOptions o = new CompareOptions();
        o.setLeft("hive:ventes.commandes");
        o.setRight("graal:lac.commandes");
        o.setKeys(List.of("id"));
        o.setMetastoreConnectionId("hms");
        o.setConnections(List.of("hms"));
        return o;
    }

    @Test
    @DisplayName("un côté hive : la conf Spark du métastore (H2d) ; le plan est le JSON de Compare.plan")
    void hiveSide() {
        Map<String, Object> model = CompareSources.build(options(), Map.of("hms", metastore()), "p");
        @SuppressWarnings("unchecked")
        Map<String, String> conf = (Map<String, String>) model.get("conf");
        assertThat(conf).containsEntry("spark.hadoop.hive.metastore.uris", "thrift://hms.corp.example:9083");
        assertThat((String) model.get("plan")).contains("\"left\":{\"kind\":\"hive\",\"database\":\"ventes\",\"table\":\"commandes\"}")
                .contains("\"keys\":[\"id\"]");
    }

    @Test
    @DisplayName("sans côté hive : aucune conf ; connexion absente, d'un autre type ou non citée : refus nommé")
    void refusals() {
        CompareOptions s3 = new CompareOptions();
        s3.setLeft("parquet:s3a://lac/x");
        s3.setRight("graal:lac.t");
        assertThat((Map<?, ?>) CompareSources.build(s3, Map.of(), "p").get("conf")).isEmpty();
        assertThatThrownBy(() -> CompareSources.build(options(), Map.of(), "p")).hasMessageContaining("not a data connection of project p");
        DataConnection hdfs = metastore();
        hdfs.setType(DataConnection.HDFS);
        assertThatThrownBy(() -> CompareSources.build(options(), Map.of("hms", hdfs), "p")).hasMessageContaining("must be a");
        CompareOptions uncited = options();
        uncited.setConnections(List.of());
        assertThatThrownBy(() -> CompareSources.build(uncited, Map.of("hms", metastore()), "p")).hasMessageContaining("options.connections");
    }

    @Test
    @DisplayName("table Hive sur un HDFS kerbérisé : conf Kerberos du namenode ; connexion hdfs d'un autre type ou non citée : refus")
    void hiveOnHdfs() {
        DataConnection nn = new DataConnection();
        nn.setId("nn");
        nn.setType(DataConnection.HDFS);
        nn.setHost("nn.corp.example");
        nn.setKerberosPrincipal("graal-svc@CORP.EXAMPLE");
        nn.setKerberosKdcs(List.of("kdc.corp.example"));
        nn.setSecretId("keytab");
        CompareOptions o = options();
        o.setHdfsConnectionId("nn");
        o.setConnections(List.of("hms", "nn"));
        @SuppressWarnings("unchecked")
        Map<String, String> conf = (Map<String, String>) CompareSources.build(o, Map.of("hms", metastore(), "nn", nn), "p").get("conf");
        assertThat(conf).containsEntry("spark.hadoop.hadoop.security.authentication", "kerberos")
                .containsKey("spark.hadoop.dfs.namenode.kerberos.principal");
        assertThatThrownBy(() -> CompareSources.build(o, Map.of("hms", metastore(), "nn", metastore()), "p"))
                .hasMessageContaining("must be an hdfs connection");
        CompareOptions uncited = options();
        uncited.setHdfsConnectionId("nn");
        assertThatThrownBy(() -> CompareSources.build(uncited, Map.of("hms", metastore(), "nn", nn), "p"))
                .hasMessageContaining("options.connections");
    }
}
