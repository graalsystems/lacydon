package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.InternalException;
import graal.systems.core.Tenant;
import graal.systems.system.DataConnection;
import graal.systems.system.Job;
import graal.systems.system.SparkOptions;
import graal.systems.system.port.DataConnectionManagerInputPort;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.ObjectProvider;
import reactor.core.publisher.Flux;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

/** The Hive metastore referenced by a Spark job (ADR 0106, lot H2d): spark_catalog on the customer's metastore. */
class HiveMetastoreConnectionsTest {

    @SuppressWarnings("unchecked")
    private static HiveMetastoreConnections connections(DataConnection... all) {
        DataConnectionManagerInputPort port = Mockito.mock(DataConnectionManagerInputPort.class);
        when(port.internalFindConnections(any(), eq("project"))).thenReturn(Flux.just(all));
        ObjectProvider<DataConnectionManagerInputPort> provider = Mockito.mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(port);
        return new HiveMetastoreConnections(provider);
    }

    private static DataConnection metastore(String id, String principal) {
        DataConnection c = new DataConnection();
        c.setId(id);
        c.setType(DataConnection.HIVE_METASTORE);
        c.setHost("HMS.lac.internal");
        if (principal != null) {
            c.setKerberosPrincipal(principal);
            c.setKerberosKdcs(List.of("kdc.lac.internal"));
            c.setSecretId("keytab");
        }
        return c;
    }

    private static Job spark(String... connections) {
        Job job = new Job();
        job.setProjectId("project");
        SparkOptions options = new SparkOptions();
        options.setConnections(List.of(connections));
        options.setConf(new HashMap<>(Map.of("spark.hadoop.hive.metastore.uris", "thrift://elsewhere:9083", "spark.sql.shuffle.partitions", "8")));
        job.setOptions(options);
        return job;
    }

    @Test
    @DisplayName("kerberized metastore cited: hive catalog, connection URI (takes precedence over the job), SASL and service principal")
    void kerberizedMetastore() {
        Job job = spark("hms", "other");
        Map<String, String> conf = connections(metastore("hms", "graal-svc@LAC.INTERNAL"))
                .sparkConf(new Tenant(), job).block(Duration.ofSeconds(5));
        assertThat(conf).containsEntry("spark.sql.catalogImplementation", "hive")
                .containsEntry("spark.hadoop.hive.metastore.uris", "thrift://hms.lac.internal:9083")
                .containsEntry("spark.hadoop.hive.metastore.sasl.enabled", "true")
                .containsEntry("spark.hadoop.hive.metastore.kerberos.principal", "hive/_HOST@LAC.INTERNAL");
        HiveMetastoreConnections.apply(job, conf);
        assertThat(((SparkOptions) job.getOptions()).getConf())
                .containsEntry("spark.hadoop.hive.metastore.uris", "thrift://hms.lac.internal:9083")
                .containsEntry("spark.sql.shuffle.partitions", "8")
                .doesNotContainKey("spark.hive.metastore.token.signature");
    }

    @Test
    @DisplayName("without a cited metastore, or outside Spark: nothing; two metastores: 400")
    void nothingOrRefused() {
        assertThat(connections(metastore("hms", null)).sparkConf(new Tenant(), spark("other")).block()).isEmpty();
        Job python = new Job();
        python.setOptions(TemplateModels.options("python"));
        assertThat(connections(metastore("hms", null)).sparkConf(new Tenant(), python).block()).isEmpty();
        assertThat(connections(metastore("hms", null)).sparkConf(new Tenant(), spark("hms")).block())
                .doesNotContainKey("spark.hadoop.hive.metastore.sasl.enabled");
        assertThatThrownBy(() -> connections(metastore("a", null), metastore("b", null)).sparkConf(new Tenant(), spark("a", "b")).block())
                .isInstanceOf(InternalException.class).hasMessageContaining("a single Hive metastore");
    }

    @Test
    @DisplayName("hive_version 4: the isolated Hive 3.1.3 client of the image; absent or 3: Spark's built-in client")
    void hive4LoadsTheIsolatedClient() {
        DataConnection four = metastore("hms", null);
        four.setHiveVersion("4");
        assertThat(connections(four).sparkConf(new Tenant(), spark("hms")).block())
                .containsEntry("spark.sql.hive.metastore.version", "3.1.3")
                .containsEntry("spark.sql.hive.metastore.jars", "path")
                .containsEntry("spark.sql.hive.metastore.jars.path", DataConnection.HIVE_4_CLIENT_JARS);
        DataConnection three = metastore("hms", null);
        three.setHiveVersion("3");
        for (DataConnection c : List.of(three, metastore("hms", null))) {
            assertThat(connections(c).sparkConf(new Tenant(), spark("hms")).block())
                    .doesNotContainKeys("spark.sql.hive.metastore.version", "spark.sql.hive.metastore.jars", "spark.sql.hive.metastore.jars.path");
        }
    }

    private static DataConnection hdfs(String id, String principal, String servicePrincipal) {
        DataConnection c = new DataConnection();
        c.setId(id);
        c.setType(DataConnection.HDFS);
        c.setHost("nn-" + id + ".lac.internal");
        if (principal != null) {
            // A kerberos_managed connection read for a run carries run/<project>@REALM IN MEMORY (lot KG1): same shape.
            c.setKerberosPrincipal(principal);
            c.setKerberosKdcs(List.of("kdc.lac.internal"));
            c.setKerberosServicePrincipal(servicePrincipal);
        }
        return c;
    }

    private static Job sparkWith(Map<String, String> conf, String... connections) {
        Job job = spark(connections);
        ((SparkOptions) job.getOptions()).setConf(new HashMap<>(conf));
        return job;
    }

    @Test
    @DisplayName("K1: kerberized hdfs cited → namenode principal of the connection (set, or the default nn/_HOST@REALM)")
    void kerberizedHdfsDerivesTheNamenodePrincipal() {
        Job job = sparkWith(Map.of("spark.sql.shuffle.partitions", "8"), "h");
        Map<String, String> conf = connections(hdfs("h", "run/project@LAC.INTERNAL", "nn/nn-h.lac.internal@LAC.INTERNAL"))
                .sparkConf(new Tenant(), job).block(Duration.ofSeconds(5));
        assertThat(conf).containsExactly(Map.entry(HiveMetastoreConnections.NAMENODE_PRINCIPAL, "nn/nn-h.lac.internal@LAC.INTERNAL"));
        HiveMetastoreConnections.apply(job, conf);
        assertThat(((SparkOptions) job.getOptions()).getConf())
                .containsEntry("spark.hadoop.dfs.namenode.kerberos.principal", "nn/nn-h.lac.internal@LAC.INTERNAL")
                .containsEntry("spark.sql.shuffle.partitions", "8");

        assertThat(connections(hdfs("h", "graal-svc@LAC.INTERNAL", null)).sparkConf(new Tenant(), spark("h")).block())
                .containsEntry("spark.hadoop.dfs.namenode.kerberos.principal", "nn/_HOST@LAC.INTERNAL");
    }

    @Test
    @DisplayName("K1: a value set by the job is kept; an empty value is replaced; the metastore keeps priority")
    void theJobKeepsItsOwnNamenodePrincipal() {
        Job own = sparkWith(Map.of("spark.hadoop.dfs.namenode.kerberos.principal", "nn/other@LAC.INTERNAL"), "h", "hms");
        Map<String, String> conf = connections(hdfs("h", "run/project@LAC.INTERNAL", null), metastore("hms", "run/project@LAC.INTERNAL"))
                .sparkConf(new Tenant(), own).block(Duration.ofSeconds(5));
        assertThat(conf).containsEntry("spark.hadoop.dfs.namenode.kerberos.principal", "nn/_HOST@LAC.INTERNAL")
                .containsEntry("spark.hadoop.hive.metastore.kerberos.principal", "hive/_HOST@LAC.INTERNAL");
        HiveMetastoreConnections.apply(own, conf);
        assertThat(((SparkOptions) own.getOptions()).getConf())
                .containsEntry("spark.hadoop.dfs.namenode.kerberos.principal", "nn/other@LAC.INTERNAL")
                .containsEntry("spark.hadoop.hive.metastore.kerberos.principal", "hive/_HOST@LAC.INTERNAL");

        Job blank = sparkWith(Map.of("spark.hadoop.dfs.namenode.kerberos.principal", " "), "h");
        HiveMetastoreConnections.apply(blank, connections(hdfs("h", "run/project@LAC.INTERNAL", null)).sparkConf(new Tenant(), blank).block());
        assertThat(((SparkOptions) blank.getOptions()).getConf())
                .containsEntry("spark.hadoop.dfs.namenode.kerberos.principal", "nn/_HOST@LAC.INTERNAL");

        // A metastore key set by the job is still replaced by the connection (H2d behavior unchanged).
        Job metastoreKey = sparkWith(Map.of("spark.hadoop.hive.metastore.kerberos.principal", "hive/elsewhere@X"), "hms");
        HiveMetastoreConnections.apply(metastoreKey,
                connections(metastore("hms", "run/project@LAC.INTERNAL")).sparkConf(new Tenant(), metastoreKey).block());
        assertThat(((SparkOptions) metastoreKey.getOptions()).getConf())
                .containsEntry("spark.hadoop.hive.metastore.kerberos.principal", "hive/_HOST@LAC.INTERNAL");
    }

    @Test
    @DisplayName("K1: several kerberized hdfs — same principal: set; different principals: nothing (ambiguous)")
    void severalHdfsConnections() {
        assertThat(connections(hdfs("a", "run/project@LAC.INTERNAL", null), hdfs("b", "run/project@LAC.INTERNAL", null))
                .sparkConf(new Tenant(), spark("a", "b")).block())
                .containsEntry("spark.hadoop.dfs.namenode.kerberos.principal", "nn/_HOST@LAC.INTERNAL");
        Job ambiguous = spark("a", "b");
        Map<String, String> conf = connections(hdfs("a", "run/project@LAC.INTERNAL", "nn/nn-a.lac.internal@LAC.INTERNAL"),
                hdfs("b", "run/project@LAC.INTERNAL", "nn/nn-b.lac.internal@LAC.INTERNAL"))
                .sparkConf(new Tenant(), ambiguous).block();
        assertThat(conf).doesNotContainKey("spark.hadoop.dfs.namenode.kerberos.principal");
        HiveMetastoreConnections.apply(ambiguous, conf);
        assertThat(((SparkOptions) ambiguous.getOptions()).getConf()).doesNotContainKey("spark.hadoop.dfs.namenode.kerberos.principal");
        // An hdfs WITHOUT Kerberos referenced next to a kerberized one does not make the principal ambiguous.
        assertThat(connections(hdfs("a", "run/project@LAC.INTERNAL", null), hdfs("b", null, null))
                .sparkConf(new Tenant(), spark("a", "b")).block())
                .containsEntry("spark.hadoop.dfs.namenode.kerberos.principal", "nn/_HOST@LAC.INTERNAL");
    }

    @Test
    @DisplayName("K1: hdfs without Kerberos, hdfs not cited, or a non-Spark job: no namenode principal")
    void noNamenodePrincipal() {
        assertThat(connections(hdfs("h", null, null)).sparkConf(new Tenant(), spark("h")).block()).isEmpty();
        assertThat(connections(hdfs("h", "run/project@LAC.INTERNAL", null)).sparkConf(new Tenant(), spark("other")).block()).isEmpty();
        Job python = new Job();
        python.setProjectId("project");
        python.setOptions(TemplateModels.options("python"));
        python.getOptions().setConnections(List.of("h"));
        assertThat(connections(hdfs("h", "run/project@LAC.INTERNAL", null)).sparkConf(new Tenant(), python).block()).isEmpty();
    }
}
