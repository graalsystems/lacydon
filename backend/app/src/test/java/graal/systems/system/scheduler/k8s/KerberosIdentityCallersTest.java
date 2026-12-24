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
import graal.systems.system.ConnectionTestRuns;
import graal.systems.system.DataConnection;
import graal.systems.system.HdfsCopyOptions;
import graal.systems.system.KerberosIdentity;
import graal.systems.system.KerberosProjection;
import graal.systems.system.KerberosRealm;
import graal.systems.system.RunConnections;
import graal.systems.system.connection.HdfsConnectionProbe;
import graal.systems.system.connection.HiveMetastoreConnectionProbe;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ADR 0114, lot K2 (PR 3), risk §8 of the K2/K3 plan: "an in-memory projection that misses a caller of
 * {@code c.kerberos()}". INVENTORY of the callers of {@code DataConnection#kerberos()}, {@code #kerberosRealm()},
 * {@code #effectiveServicePrincipal()}, {@code #getKerberosPrincipal()}, {@code #getKerberosKdcs()} in {@code src/main}
 * (listed on 2026-11-25 by {@code grep}) — one test per caller, on a connection that designates an identity
 * ({@code kerberos_identity_id}) as projected when a run reads it:
 *
 * <ol>
 *   <li>{@code KerberosConnections} (run ticket) — {@code KerberosConnectionsTest} (section K2);</li>
 *   <li>{@code RunConnections#of} (egress: KDC of the separately declared realm) — here and {@code RunConnectionsTest};</li>
 *   <li>{@code HiveMetastoreConnections} (metastore Spark conf, namenode principal) — here;</li>
 *   <li>{@code CompareSources}, {@code HdfsCopySources}, {@code HadoopAssessSources}, {@code IcebergMigrationSources} — here;</li>
 *   <li>{@code DedicatedHiveCatalogs} (dedicated Trino: model, password refusal) — here and {@code DedicatedHiveCatalogsKerberosIdentityTest};</li>
 *   <li>{@code ConnectionTestRuns#kerberos} and {@code #kerberosModel} (probe of lot K4) — here;</li>
 *   <li>{@code HdfsConnectionProbe}, {@code HiveMetastoreConnectionProbe} (graal-api: never Kerberos, even unprojected) — here;</li>
 *   <li>{@code DataConnectionManager} (projection, test, inspection) — {@code DataConnectionKerberosIdentityTest};</li>
 *   <li>{@code DataConnections} (validation on write) — {@code KerberosIdentityContextTest} (unchanged);</li>
 *   <li>{@code R2dbcDataConnectionRepositoryAdapterImpl} (write): the projection is never written — a projected
 *       connection is only read by {@code internalFindConnections}, and its projection is transient
 *       ({@code DataConnectionKerberosIdentityTest#projectionIsNeverSerialized}).</li>
 * </ol>
 */
class KerberosIdentityCallersTest {

    /** A connection that designates the keytab identity {@code svc-graal@AD.ACME.FR}, projected. */
    static DataConnection projected(String id, String type, String host) {
        KerberosIdentity identity = new KerberosIdentity();
        identity.setId("i-1");
        identity.setSource(KerberosIdentity.KEYTAB);
        identity.setPrincipal("svc-graal@AD.ACME.FR");
        identity.setSecretId("kt-1");
        KerberosRealm realm = new KerberosRealm();
        realm.setId("realm-ad");
        realm.setName("AD.ACME.FR");
        realm.setKdcs(List.of("dc1.ad.acme.fr"));
        DataConnection c = new DataConnection();
        c.setId(id);
        c.setType(type);
        c.setHost(host);
        c.setKerberosIdentityId("i-1");
        c.setKerberosPrincipal(identity.getPrincipal());
        c.setKerberosKdcs(realm.getKdcs());
        c.setKerberosProjection(new KerberosProjection(identity, realm, List.of()));
        return c;
    }

    @Test
    @DisplayName("RunConnections#of: the service host AND the KDCs of the declared realm (realmKdcs), never as an ordinary host")
    void runConnections() {
        RunConnections.Destinations d = RunConnections.of(List.of(projected("nn", DataConnection.HDFS, "nn.ad.acme.fr")));
        assertThat(d.realmKdcs()).containsExactly("dc1.ad.acme.fr:88");
        assertThat(d.hostPorts()).contains("nn.ad.acme.fr:8020").doesNotContain("dc1.ad.acme.fr:88");
    }

    @Test
    @DisplayName("HiveMetastoreConnections: SASL metastore, principal hive/_HOST@REALM of the identity; HDFS: namenode principal")
    void hiveMetastoreConnections() {
        Map<String, String> conf = HiveMetastoreConnections.conf(projected("hms", DataConnection.HIVE_METASTORE, "hms.ad.acme.fr"));
        assertThat(conf).containsEntry("spark.hadoop.hive.metastore.sasl.enabled", "true")
                .containsEntry("spark.hadoop.hive.metastore.kerberos.principal", "hive/_HOST@AD.ACME.FR");
        assertThat(HiveMetastoreConnections.uniqueNamenodePrincipal(List.of(projected("nn", DataConnection.HDFS, "nn.ad.acme.fr"))))
                .isEqualTo("nn/_HOST@AD.ACME.FR");
        assertThat(HiveMetastoreConnections.hdfsConf(List.of(projected("nn", DataConnection.HDFS, "nn.ad.acme.fr")))).isNotEmpty();
    }

    @Test
    @DisplayName("CompareSources: Hive table on the identity's HDFS — namenode Kerberos conf")
    @SuppressWarnings("unchecked")
    void compareSources() {
        DataConnection hms = new DataConnection();
        hms.setId("hms");
        hms.setType(DataConnection.HIVE_METASTORE);
        hms.setHost("hms.corp.example");
        CompareOptions o = new CompareOptions();
        o.setLeft("hive:ventes.orders");
        o.setRight("graal:lac.orders");
        o.setKeys(List.of("id"));
        o.setMetastoreConnectionId("hms");
        o.setHdfsConnectionId("nn");
        o.setConnections(List.of("hms", "nn"));
        Map<String, String> conf = (Map<String, String>) CompareSources.build(o, Map.of("hms", hms, "nn", projected("nn", DataConnection.HDFS, "nn.ad.acme.fr")), "p")
                .get("conf");
        assertThat(conf).containsEntry("spark.hadoop.hadoop.security.authentication", "kerberos")
                .containsEntry("spark.hadoop.dfs.namenode.kerberos.principal", "nn/_HOST@AD.ACME.FR");
    }

    @Test
    @DisplayName("HdfsCopySources: kerberized HDFS client of the identity, no simple user")
    void hdfsCopySources() {
        HdfsCopyOptions o = HdfsCopySourcesTest.options();
        Map<String, Object> model = HdfsCopySources.build(o, Map.of("nn", projected("nn", DataConnection.HDFS, "nn.ad.acme.fr")), "p");
        assertThat(model).doesNotContainKey("user").containsEntry("conf", Map.of("hadoop.security.authentication", "kerberos",
                "dfs.namenode.kerberos.principal", "nn/_HOST@AD.ACME.FR"));
    }

    @Test
    @DisplayName("HadoopAssessSources: the run ticket (kerberos=true), without a simple user, no principal or keytab in the JSON")
    @SuppressWarnings("unchecked")
    void hadoopAssessSources() {
        Map<String, Object> config = HadoopAssessSources.build(HadoopAssessSourcesTest.options(), HadoopAssessSourcesTest.byId(
                HadoopAssessSourcesTest.http("rm", "http://rm.corp.example:8088", "none"),
                HadoopAssessSourcesTest.http("oozie", "http://oozie.corp.example:11000", "none"),
                projected("nn", DataConnection.HDFS, "nn.ad.acme.fr")), "p");
        assertThat(config).containsEntry("kerberos", true);
        assertThat(((Map<String, Object>) config.get("sources")).get("webhdfs")).isEqualTo(Map.of("url", "http://nn.ad.acme.fr:9870"));
        assertThat(HadoopAssessSources.json(config)).doesNotContain("kt-1", "svc-graal");
    }

    @Test
    @DisplayName("IcebergMigrationSources: SASL metastore and kerberized HDFS of the identity, no secret in the template")
    @SuppressWarnings("unchecked")
    void icebergMigrationSources() {
        Map<String, Object> model = IcebergMigrationSources.build(IcebergMigrationSourcesTest.options(null),
                Map.of("hms", projected("hms", DataConnection.HIVE_METASTORE, "hms.ad.acme.fr"), "nn", projected("nn", DataConnection.HDFS, "nn.ad.acme.fr")), "p");
        Map<String, String> conf = (Map<String, String>) model.get("conf");
        assertThat(conf).containsEntry("spark.hadoop.hive.metastore.sasl.enabled", "true")
                .containsEntry("spark.hadoop.dfs.namenode.kerberos.principal", "nn/_HOST@AD.ACME.FR");
        assertThat(model.toString()).doesNotContain("kt-1");
    }

    @Test
    @DisplayName("DedicatedHiveCatalogs#model: principal and krb5.conf of the identity's realm, SASL metastore")
    @SuppressWarnings("unchecked")
    void dedicatedHiveCatalogsModel() {
        Map<String, Object> model = DedicatedHiveCatalogs.model(projected("hms", DataConnection.HIVE_METASTORE, "hms.ad.acme.fr"),
                projected("nn", DataConnection.HDFS, "nn.ad.acme.fr"));
        Map<String, Object> kerberos = (Map<String, Object>) model.get("kerberos");
        assertThat(kerberos).containsEntry("principal", "svc-graal@AD.ACME.FR").containsEntry("metastore", true).containsEntry("hdfs", true)
                .containsEntry("metastorePrincipal", "hive/_HOST@AD.ACME.FR");
        assertThat((String) kerberos.get("krb5Conf")).contains("default_realm = AD.ACME.FR", "kdc = dc1.ad.acme.fr");
    }

    @Test
    @DisplayName("ConnectionTestRuns: a connection with an identity goes through the Kerberos probe (projected OR not: never the simple path)")
    void connectionTestRuns() {
        DataConnection c = projected("nn", DataConnection.HDFS, "nn.ad.acme.fr");
        assertThat(ConnectionTestRuns.kerberos(c)).isTrue();
        assertThat(ConnectionTestRuns.kerberosModel(c, Map.of())).containsEntry("serviceName", "nn").containsEntry("host", "nn.ad.acme.fr");
        DataConnection unprojected = new DataConnection();
        unprojected.setType(DataConnection.HDFS);
        unprojected.setKerberosIdentityId("i-1");
        assertThat(ConnectionTestRuns.kerberos(unprojected)).as("not projected: refused by the scheduler (no ticket), never simple").isTrue();
    }

    @Test
    @DisplayName("graal-api probes (HDFS, metastore): a connection with an identity, even NOT projected, is never served with simple authentication")
    void directProbesNeverServeAnIdentity() {
        DataConnection unprojected = new DataConnection();
        unprojected.setId("nn");
        unprojected.setType(DataConnection.HDFS);
        unprojected.setHost("nn.ad.acme.fr");
        unprojected.setKerberosIdentityId("i-1");
        // The guard raises 501 connection.kerberos.inspect BEFORE any network call; the test returns it as a failure, never a plain success.
        assertThat(new HdfsConnectionProbe().test(unprojected, null).isOk()).isFalse();
        DataConnection hms = new DataConnection();
        hms.setId("hms");
        hms.setType(DataConnection.HIVE_METASTORE);
        hms.setHost("hms.ad.acme.fr");
        hms.setKerberosIdentityId("i-1");
        assertThat(new HiveMetastoreConnectionProbe().test(hms, null).isOk()).isFalse();
    }
}
