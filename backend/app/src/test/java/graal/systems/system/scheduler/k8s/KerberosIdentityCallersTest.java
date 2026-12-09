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
 * ADR 0114, lot K2 (PR 3), risque §8 du plan K2/K3 : « une projection en mémoire qui manque un appelant de
 * {@code c.kerberos()} ». INVENTAIRE des appelants de {@code DataConnection#kerberos()}, {@code #kerberosRealm()},
 * {@code #effectiveServicePrincipal()}, {@code #getKerberosPrincipal()}, {@code #getKerberosKdcs()} dans {@code src/main}
 * (relevé le 2026-11-25 par {@code grep}) — un test par appelant, sur une connexion qui désigne une identité
 * ({@code kerberos_identity_id}) telle que la projette la lecture d'un run :
 *
 * <ol>
 *   <li>{@code KerberosConnections} (ticket du run) — {@code KerberosConnectionsTest} (section K2) ;</li>
 *   <li>{@code RunConnections#of} (egress : KDC du realm déclaré à part) — ici et {@code RunConnectionsTest} ;</li>
 *   <li>{@code HiveMetastoreConnections} (conf Spark du métastore, principal du namenode) — ici ;</li>
 *   <li>{@code CompareSources}, {@code HdfsCopySources}, {@code HadoopAssessSources}, {@code IcebergMigrationSources} — ici ;</li>
 *   <li>{@code DedicatedHiveCatalogs} (Trino dédié : modèle, refus du mot de passe) — ici et {@code DedicatedHiveCatalogsKerberosIdentityTest} ;</li>
 *   <li>{@code ConnectionTestRuns#kerberos} et {@code #kerberosModel} (sonde du lot K4) — ici ;</li>
 *   <li>{@code HdfsConnectionProbe}, {@code HiveMetastoreConnectionProbe} (graal-api : jamais Kerberos, même non projetée) — ici ;</li>
 *   <li>{@code DataConnectionManager} (projection, test, inspection) — {@code DataConnectionKerberosIdentityTest} ;</li>
 *   <li>{@code DataConnections} (validation à l'écriture) — {@code KerberosIdentityContextTest} (inchangé) ;</li>
 *   <li>{@code R2dbcDataConnectionRepositoryAdapterImpl} (écriture) : la projection n'est jamais écrite — une connexion
 *       projetée n'est lue que par {@code internalFindConnections}, et sa projection est transitoire
 *       ({@code DataConnectionKerberosIdentityTest#projectionIsNeverSerialized}).</li>
 * </ol>
 */
class KerberosIdentityCallersTest {

    /** Une connexion qui désigne l'identité keytab {@code svc-graal@AD.ACME.FR}, projetée. */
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
    @DisplayName("RunConnections#of : l'hôte du service ET les KDC du realm déclaré (realmKdcs), jamais en hôte ordinaire")
    void runConnections() {
        RunConnections.Destinations d = RunConnections.of(List.of(projected("nn", DataConnection.HDFS, "nn.ad.acme.fr")));
        assertThat(d.realmKdcs()).containsExactly("dc1.ad.acme.fr:88");
        assertThat(d.hostPorts()).contains("nn.ad.acme.fr:8020").doesNotContain("dc1.ad.acme.fr:88");
    }

    @Test
    @DisplayName("HiveMetastoreConnections : métastore SASL, principal hive/_HOST@REALM de l'identité ; HDFS : principal du namenode")
    void hiveMetastoreConnections() {
        Map<String, String> conf = HiveMetastoreConnections.conf(projected("hms", DataConnection.HIVE_METASTORE, "hms.ad.acme.fr"));
        assertThat(conf).containsEntry("spark.hadoop.hive.metastore.sasl.enabled", "true")
                .containsEntry("spark.hadoop.hive.metastore.kerberos.principal", "hive/_HOST@AD.ACME.FR");
        assertThat(HiveMetastoreConnections.uniqueNamenodePrincipal(List.of(projected("nn", DataConnection.HDFS, "nn.ad.acme.fr"))))
                .isEqualTo("nn/_HOST@AD.ACME.FR");
        assertThat(HiveMetastoreConnections.hdfsConf(List.of(projected("nn", DataConnection.HDFS, "nn.ad.acme.fr")))).isNotEmpty();
    }

    @Test
    @DisplayName("CompareSources : table Hive sur le HDFS de l'identité — conf Kerberos du namenode")
    @SuppressWarnings("unchecked")
    void compareSources() {
        DataConnection hms = new DataConnection();
        hms.setId("hms");
        hms.setType(DataConnection.HIVE_METASTORE);
        hms.setHost("hms.corp.example");
        CompareOptions o = new CompareOptions();
        o.setLeft("hive:ventes.commandes");
        o.setRight("graal:lac.commandes");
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
    @DisplayName("HdfsCopySources : client HDFS kerbérisé de l'identité, pas d'utilisateur simple")
    void hdfsCopySources() {
        HdfsCopyOptions o = HdfsCopySourcesTest.options();
        Map<String, Object> model = HdfsCopySources.build(o, Map.of("nn", projected("nn", DataConnection.HDFS, "nn.ad.acme.fr")), "p");
        assertThat(model).doesNotContainKey("user").containsEntry("conf", Map.of("hadoop.security.authentication", "kerberos",
                "dfs.namenode.kerberos.principal", "nn/_HOST@AD.ACME.FR"));
    }

    @Test
    @DisplayName("HadoopAssessSources : le ticket du run (kerberos=true), sans utilisateur simple, sans principal ni keytab au JSON")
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
    @DisplayName("IcebergMigrationSources : métastore SASL et HDFS kerbérisé de l'identité, aucun secret au modèle")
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
    @DisplayName("DedicatedHiveCatalogs#model : principal et krb5.conf du realm de l'identité, métastore SASL")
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
    @DisplayName("ConnectionTestRuns : une connexion à identité passe par la sonde Kerberos (projetée OU non : jamais le chemin simple)")
    void connectionTestRuns() {
        DataConnection c = projected("nn", DataConnection.HDFS, "nn.ad.acme.fr");
        assertThat(ConnectionTestRuns.kerberos(c)).isTrue();
        assertThat(ConnectionTestRuns.kerberosModel(c, Map.of())).containsEntry("serviceName", "nn").containsEntry("host", "nn.ad.acme.fr");
        DataConnection unprojected = new DataConnection();
        unprojected.setType(DataConnection.HDFS);
        unprojected.setKerberosIdentityId("i-1");
        assertThat(ConnectionTestRuns.kerberos(unprojected)).as("non projetée : refusée par l'ordonnanceur (pas de ticket), jamais simple").isTrue();
    }

    @Test
    @DisplayName("sondes de graal-api (HDFS, métastore) : une connexion à identité, même NON projetée, n'est jamais servie en authentification simple")
    void directProbesNeverServeAnIdentity() {
        DataConnection unprojected = new DataConnection();
        unprojected.setId("nn");
        unprojected.setType(DataConnection.HDFS);
        unprojected.setHost("nn.ad.acme.fr");
        unprojected.setKerberosIdentityId("i-1");
        // La garde lève 501 connection.kerberos.inspect AVANT tout appel réseau ; le test la rend en échec, jamais en succès simple.
        assertThat(new HdfsConnectionProbe().test(unprojected, null).isOk()).isFalse();
        DataConnection hms = new DataConnection();
        hms.setId("hms");
        hms.setType(DataConnection.HIVE_METASTORE);
        hms.setHost("hms.ad.acme.fr");
        hms.setKerberosIdentityId("i-1");
        assertThat(new HiveMetastoreConnectionProbe().test(hms, null).isOk()).isFalse();
    }
}
