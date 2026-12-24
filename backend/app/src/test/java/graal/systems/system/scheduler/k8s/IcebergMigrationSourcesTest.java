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
import graal.systems.system.IcebergMigration;
import graal.systems.system.IcebergMigrationOptions;
import graal.systems.system.Job;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class IcebergMigrationSourcesTest {

    static DataConnection metastore(boolean kerberos) {
        DataConnection c = new DataConnection();
        c.setId("hms");
        c.setType(DataConnection.HIVE_METASTORE);
        c.setHost("hms.corp.example");
        if (kerberos) {
            c.setKerberosPrincipal("graal-svc@CORP.EXAMPLE");
            c.setKerberosKdcs(List.of("kdc.corp.example"));
            c.setSecretId("keytab");
        }
        return c;
    }

    static IcebergMigrationOptions options(String action) {
        IcebergMigrationOptions o = new IcebergMigrationOptions();
        o.setMetastoreConnectionId("hms");
        o.setHdfsConnectionId("nn");
        o.setTables(List.of("ventes.orders"));
        o.setAction(action);
        o.setAllowMigrate(true);
        Job job = new Job();
        job.setOptions(o);
        IcebergMigration.normalize(job);
        return o;
    }

    @Test
    @DisplayName("kerberized copy: the customer's metastore (SASL), kerberized HDFS client, JSON plan; no secret")
    @SuppressWarnings("unchecked")
    void copy() {
        DataConnection nn = HadoopAssessSourcesTest.hdfs("nn", true);
        Map<String, Object> model = IcebergMigrationSources.build(options(null), Map.of("hms", metastore(true), "nn", nn), "p");
        Map<String, String> conf = (Map<String, String>) model.get("conf");
        assertThat(conf).containsEntry("spark.sql.catalogImplementation", "hive")
                .containsEntry("spark.hadoop.hive.metastore.uris", "thrift://hms.corp.example:9083")
                .containsEntry("spark.hadoop.hive.metastore.sasl.enabled", "true")
                .containsEntry("spark.hadoop.dfs.namenode.kerberos.principal", "nn/_HOST@EXAMPLE.COM")
                .doesNotContainKey("spark.sql.catalog.spark_catalog");
        assertThat(model.get("plan")).isEqualTo("{\"action\":\"copy\",\"tables\":[\"ventes.orders\"]}");
        assertThat(model.toString()).doesNotContain("keytab");
    }

    @Test
    @DisplayName("migrate: the session catalog becomes Iceberg's on the metastore; explicit refusals of the connections")
    @SuppressWarnings("unchecked")
    void migrateAndRefusals() {
        Map<String, Object> model = IcebergMigrationSources.build(options("migrate"),
                Map.of("hms", metastore(false), "nn", HadoopAssessSourcesTest.hdfs("nn", false)), "p");
        assertThat((Map<String, String>) model.get("conf"))
                .containsEntry("spark.sql.catalog.spark_catalog", "org.apache.iceberg.spark.SparkSessionCatalog")
                .containsEntry("spark.sql.catalog.spark_catalog.type", "hive");
        assertThatThrownBy(() -> IcebergMigrationSources.build(options(null), Map.of("nn", HadoopAssessSourcesTest.hdfs("nn", false)), "p"))
                .hasMessageContaining("not a data connection of project p");
        assertThatThrownBy(() -> IcebergMigrationSources.build(options(null),
                Map.of("hms", HadoopAssessSourcesTest.hdfs("hms", false), "nn", HadoopAssessSourcesTest.hdfs("nn", false)), "p"))
                .hasMessageContaining("must be a hive-metastore connection");
        IcebergMigrationOptions notCited = options(null);
        notCited.setConnections(List.of("hms"));
        assertThatThrownBy(() -> IcebergMigrationSources.build(notCited,
                Map.of("hms", metastore(false), "nn", HadoopAssessSourcesTest.hdfs("nn", false)), "p"))
                .hasMessageContaining("not in options.connections");
    }

    @Test
    @DisplayName("snapshot: Iceberg session catalog on a disposable hadoop catalog, never the HiveCatalog")
    @SuppressWarnings("unchecked")
    void snapshotSessionCatalog() {
        Map<String, Object> model = IcebergMigrationSources.build(options("snapshot"),
                Map.of("hms", metastore(false), "nn", HadoopAssessSourcesTest.hdfs("nn", false)), "p");
        assertThat((Map<String, String>) model.get("conf"))
                .containsEntry("spark.sql.catalog.spark_catalog", "org.apache.iceberg.spark.SparkSessionCatalog")
                .containsEntry("spark.sql.catalog.spark_catalog.type", "hadoop")
                .containsEntry("spark.sql.catalog.spark_catalog.warehouse", "/tmp/graal-session-catalog")
                .doesNotContainKey("spark.sql.hive.metastore.version");
    }

    @Test
    @DisplayName("Hive 4.x: the image's isolated 3.1.3 client for copy, snapshot, add_files; migrate refused by naming it")
    @SuppressWarnings("unchecked")
    void hive4() {
        DataConnection hms = metastore(false);
        hms.setHiveVersion("4");
        Map<String, DataConnection> byId = Map.of("hms", hms, "nn", HadoopAssessSourcesTest.hdfs("nn", false));
        for (String action : List.of("copy", "snapshot", "add_files")) {
            assertThat((Map<String, String>) IcebergMigrationSources.build(options(action), byId, "p").get("conf")).as(action)
                    .containsEntry("spark.sql.hive.metastore.version", "3.1.3")
                    .containsEntry("spark.sql.hive.metastore.jars", "path")
                    .containsEntry("spark.sql.hive.metastore.jars.path", "file:///opt/graal/hive-3.1/*.jar")
                    .doesNotContainEntry("spark.sql.catalog.spark_catalog.type", "hive");
        }
        assertThatThrownBy(() -> IcebergMigrationSources.build(options("migrate"), byId, "p"))
                .hasMessageContaining("cannot read a Hive 4.x metastore (connection hms, hive_version 4)")
                .hasMessageContaining("use snapshot, add_files or copy");
    }
}

