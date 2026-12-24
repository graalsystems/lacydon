package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.InternalException;
import graal.systems.system.DataConnection;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** A kerberized {@code hdfs} connection (ADR 0105, lot H1): principal, KDC, keytab and datanodes, in closed form. */
class DataConnectionKerberosTest {

    private static DataConnection hdfs() {
        DataConnection c = new DataConnection();
        c.setName("datalake");
        c.setType(DataConnection.HDFS);
        c.setHost("NameNode.example.com");
        c.setKerberosPrincipal(" graal-svc/etl@EXAMPLE.COM ");
        c.setKerberosKdcs(List.of("KDC1.example.com", "kdc2.example.com:750", "kdc1.example.com"));
        c.setSecretId("keytab-datalake");
        c.setUsername("ignored");
        return c;
    }

    private static void assertInvalid(DataConnection c, String message) {
        assertThatThrownBy(() -> DataConnections.validate(c)).isInstanceOfSatisfying(InternalException.class, e -> {
            assertThat(e.getError().getCode()).isEqualTo("CONNECTION_INVALID");
            assertThat(e.getMessage()).contains(message);
        });
    }

    @Test
    @DisplayName("principal, KDCs (no duplicate, lowercase), keytab required; the simple user is cleared")
    void aKerberosConnectionIsNormalised() {
        DataConnection c = DataConnections.validate(hdfs());
        assertThat(c.kerberos()).isTrue();
        assertThat(c.getKerberosPrincipal()).isEqualTo("graal-svc/etl@EXAMPLE.COM");
        assertThat(c.kerberosRealm()).isEqualTo("EXAMPLE.COM");
        assertThat(c.getKerberosKdcs()).containsExactly("kdc1.example.com", "kdc2.example.com:750");
        assertThat(c.getUsername()).isNull();
        assertThat(c.effectiveServicePrincipal()).isEqualTo("nn/_HOST@EXAMPLE.COM");
    }

    @Test
    @DisplayName("a malformed principal, missing or malformed KDCs, a missing keytab: explicit 400")
    void malformedKerberosIsRefused() {
        for (String principal : List.of("graal-svc", "graal svc@EXAMPLE.COM", "a@b@c", "x\n@EXAMPLE.COM", "\"x\"@EXAMPLE.COM")) {
            DataConnection c = hdfs();
            c.setKerberosPrincipal(principal);
            assertInvalid(c, "kerberos_principal");
        }
        DataConnection noKdc = hdfs();
        noKdc.setKerberosKdcs(null);
        assertInvalid(noKdc, "kerberos_kdcs is required");
        // Security review of #941, no. 2: an address DISGUISED as a name (glibc reads 0x7f.1 as 127.0.0.1,
        // 0xa9.0xfe.0xa9.0xfe as 169.254.169.254) — a numeric or hexadecimal last label without being a strict IPv4.
        for (String kdc : List.of("kdc.example.com:0", "kdc.example.com:99999", "kdc example.com", "kdc.example.com\n[x]",
                "0x7f.1", "0x7f000001:88", "2130706433", "0xa9.0xfe.0xa9.0xfe:88", "127.1", "010.0.0.1")) {
            DataConnection c = hdfs();
            c.setKerberosKdcs(List.of(kdc));
            assertInvalid(c, "kerberos_kdcs");
        }
        DataConnection noKeytab = hdfs();
        noKeytab.setSecretId(null);
        assertInvalid(noKeytab, "secret_id is required");
    }

    @Test
    @DisplayName("without a principal: simple authentication, no secret, no KDC; datanodes remain allowed")
    void simpleAuthenticationStaysSimple() {
        DataConnection simple = hdfs();
        simple.setKerberosPrincipal(null);
        simple.setKerberosKdcs(null);
        simple.setSecretId(null);
        simple.setDatanodes(List.of("DN1.example.com", "dn2.example.com"));
        DataConnection c = DataConnections.validate(simple);
        assertThat(c.kerberos()).isFalse();
        assertThat(c.getUsername()).isEqualTo("ignored");
        assertThat(c.getDatanodes()).containsExactly("dn1.example.com", "dn2.example.com");

        DataConnection kdcWithoutPrincipal = hdfs();
        kdcWithoutPrincipal.setKerberosPrincipal(null);
        kdcWithoutPrincipal.setSecretId(null);
        assertInvalid(kdcWithoutPrincipal, "need kerberos_principal");

        DataConnection secretWithoutPrincipal = hdfs();
        secretWithoutPrincipal.setKerberosPrincipal(null);
        secretWithoutPrincipal.setKerberosKdcs(null);
        assertInvalid(secretWithoutPrincipal, "set kerberos_principal");

        DataConnection badDatanode = hdfs();
        badDatanode.setDatanodes(List.of("dn1.example.com:9864"));
        assertInvalid(badDatanode, "datanodes");
    }

    @Test
    @DisplayName("a connection that is not hdfs loses its Kerberos fields and its datanodes")
    void otherTypesLoseKerberos() {
        DataConnection c = new DataConnection();
        c.setName("pg");
        c.setType(DataConnection.POSTGRESQL);
        c.setHost("db.example.com");
        c.setDatabase("ventes");
        c.setUsername("etl");
        c.setSecretId("pg-password");
        c.setKerberosPrincipal("graal-svc@EXAMPLE.COM");
        c.setKerberosKdcs(List.of("kdc.example.com"));
        c.setKerberosServicePrincipal("nn/_HOST@EXAMPLE.COM");
        c.setDatanodes(List.of("dn1.example.com"));
        DataConnection validated = DataConnections.validate(c);
        assertThat(validated.getKerberosPrincipal()).isNull();
        assertThat(validated.getKerberosKdcs()).isNull();
        assertThat(validated.getKerberosServicePrincipal()).isNull();
        assertThat(validated.getDatanodes()).isNull();
        assertThat(validated.kerberos()).isFalse();
    }

    // --- lot KG1 : kerberos_managed -----------------------------------------------------------------------------------

    private static DataConnection managed(String type) {
        DataConnection c = new DataConnection();
        c.setName("datalake");
        c.setType(type);
        c.setHost("nn.example.com");
        c.setKerberosManaged(true);
        c.setUsername("ignored");
        return c;
    }

    @Test
    @DisplayName("kerberos_managed: hdfs and hive-metastore without principal, KDC or keytab; user cleared, service kept")
    void managedKerberosIsValid() {
        DataConnection hdfs = DataConnections.validate(managed(DataConnection.HDFS));
        assertThat(hdfs.managedKerberos()).isTrue();
        assertThat(hdfs.kerberos()).as("identified only when read for a run").isFalse();
        assertThat(hdfs.getUsername()).isNull();
        DataConnection metastore = managed(DataConnection.HIVE_METASTORE);
        metastore.setKerberosServicePrincipal("hive/hms.example.com@ACME.GRAAL");
        assertThat(DataConnections.validate(metastore).getKerberosServicePrincipal()).isEqualTo("hive/hms.example.com@ACME.GRAAL");
        DataConnection off = managed(DataConnection.HDFS);
        off.setKerberosManaged(false);
        assertThat(DataConnections.validate(off).getKerberosManaged()).as("never false: absent").isNull();
    }

    @Test
    @DisplayName("kerberos_managed with kerberos_principal, kerberos_kdcs or secret_id: explicit 400; on another type: cleared")
    void managedKerberosIsExclusive() {
        DataConnection withPrincipal = managed(DataConnection.HDFS);
        withPrincipal.setKerberosPrincipal("svc@EXAMPLE.COM");
        assertInvalid(withPrincipal, "kerberos_managed excludes");
        DataConnection withKdcs = managed(DataConnection.HDFS);
        withKdcs.setKerberosKdcs(List.of("kdc.example.com"));
        assertInvalid(withKdcs, "kerberos_managed excludes");
        DataConnection withSecret = managed(DataConnection.HIVE_METASTORE);
        withSecret.setSecretId("keytab");
        assertInvalid(withSecret, "kerberos_managed excludes");
        DataConnection other = new DataConnection();
        other.setType("postgresql");
        other.setKerberosManaged(true);
        assertThat(other.managedKerberos()).as("only hdfs and hive-metastore").isFalse();
    }

    // --- ADR 0114 K0 bench: an EXTERNAL Kafka broker with SASL GSSAPI -------------------------------------------------

    private static DataConnection kafka() {
        DataConnection c = new DataConnection();
        c.setName("broker");
        c.setType(" Kafka ");
        c.setHost("Kafka.Team-Data.svc.cluster.local");
        c.setUsername("ignored");
        c.setPath("/ignored");
        return c;
    }

    @Test
    @DisplayName("kafka: user-declared only when kerberized — managed KDC or keytab; port 9092, service kafka/_HOST")
    void aKerberizedKafkaConnectionIsDeclarable() {
        DataConnection managed = kafka();
        managed.setKerberosManaged(true);
        managed.setKerberosServicePrincipal("kafka/kafka.team-data.svc.cluster.local@ACME.GRAAL");
        DataConnection m = DataConnections.validate(managed);
        assertThat(m.getType()).isEqualTo(DataConnection.KAFKA);
        assertThat(m.managedKerberos()).isTrue();
        assertThat(m.getHost()).isEqualTo("kafka.team-data.svc.cluster.local");
        assertThat(m.destination()).as("the run's egress").isEqualTo("kafka.team-data.svc.cluster.local:9092");
        assertThat(m.getUsername()).isNull();
        assertThat(m.getPath()).isNull();
        assertThat(m.getKerberosServicePrincipal()).isEqualTo("kafka/kafka.team-data.svc.cluster.local@ACME.GRAAL");

        DataConnection keytab = kafka();
        keytab.setPort(9093);
        keytab.setKerberosPrincipal("svc-graal@AD.EXAMPLE.COM");
        keytab.setKerberosKdcs(List.of("dc1.ad.example.com"));
        keytab.setSecretId("keytab-kafka");
        DataConnection k = DataConnections.validate(keytab);
        assertThat(k.kerberos()).isTrue();
        assertThat(k.effectiveServicePrincipal()).isEqualTo("kafka/_HOST@AD.EXAMPLE.COM");
        assertThat(k.destination()).isEqualTo("kafka.team-data.svc.cluster.local:9093");

        graal.systems.system.ManagedKdc kdc = new graal.systems.system.ManagedKdc();
        kdc.setRealm("ACME.GRAAL");
        kdc.setHost("kdc-abc.tenant-acme.svc.cluster.local");
        DataConnection read = DataConnectionManager.withManagedIdentity(m, "p1", kdc);
        assertThat(read.kerberos()).as("identified for a run like hdfs and hive-metastore").isTrue();
        assertThat(read.getKerberosPrincipal()).isEqualTo("run/p1@ACME.GRAAL");
    }

    @Test
    @DisplayName("kafka without Kerberos: 400 (PLAIN/SCRAM brokers are external flows); no rpc_port or datanodes; trino and pulsar unchanged")
    void kafkaWithoutKerberosStaysManagedOnly() {
        assertInvalid(kafka(), "a kafka connection is declared only with Kerberos");
        DataConnection withDatanodes = kafka();
        withDatanodes.setKerberosManaged(true);
        withDatanodes.setDatanodes(List.of("kafka-1.team-data.svc.cluster.local"));
        assertInvalid(withDatanodes, "kafka takes neither rpc_port nor datanodes");
        DataConnection noKdc = kafka();
        noKdc.setKerberosPrincipal("svc@EXAMPLE.COM");
        noKdc.setSecretId("keytab");
        assertInvalid(noKdc, "kerberos_kdcs is required");
        DataConnection mixed = kafka();
        mixed.setKerberosManaged(true);
        mixed.setSecretId("keytab");
        assertInvalid(mixed, "kerberos_managed excludes");
        for (String type : List.of(DataConnection.TRINO, DataConnection.PULSAR)) {
            DataConnection other = kafka();
            other.setType(type);
            other.setKerberosManaged(true);
            assertInvalid(other, "created by graal");
        }
    }

    @Test
    @DisplayName("read for a run: kerberos_managed becomes run/<project>@REALM on the managed KDC, in memory; without a KDC, unchanged")
    void managedIdentityAtReadTime() {
        graal.systems.system.ManagedKdc kdc = new graal.systems.system.ManagedKdc();
        kdc.setRealm("ACME.GRAAL");
        kdc.setHost("kdc-abc.tenant-acme.svc.cluster.local");
        DataConnection stored = DataConnections.validate(managed(DataConnection.HDFS));
        DataConnection read = DataConnectionManager.withManagedIdentity(stored, "p1", kdc);
        assertThat(read).isNotSameAs(stored);
        assertThat(read.kerberos()).isTrue();
        assertThat(read.getKerberosPrincipal()).isEqualTo("run/p1@ACME.GRAAL");
        assertThat(read.getKerberosKdcs()).containsExactly("kdc-abc.tenant-acme.svc.cluster.local:88");
        assertThat(read.effectiveServicePrincipal()).isEqualTo("nn/_HOST@ACME.GRAAL");
        assertThat(stored.getKerberosPrincipal()).as("nothing written on the row read").isNull();
        assertThat(DataConnectionManager.withManagedIdentity(stored, "p1", null)).isSameAs(stored);
    }
}
