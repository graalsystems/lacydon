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
import graal.systems.system.RunConnections;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** La connexion {@code hive-metastore} (ADR 0106, lot H2a) : hôte, 9083, et Kerberos ou rien. */
class DataConnectionHiveMetastoreTest {

    private static DataConnection metastore() {
        DataConnection c = new DataConnection();
        c.setId("hms");
        c.setName("metastore du lac");
        c.setType("Hive-Metastore");
        c.setHost("HMS.example.com");
        return c;
    }

    private static void assertInvalid(DataConnection c, String message) {
        assertThatThrownBy(() -> DataConnections.validate(c)).isInstanceOfSatisfying(InternalException.class, e -> {
            assertThat(e.getError().getCode()).isEqualTo("CONNECTION_INVALID");
            assertThat(e.getMessage()).contains(message);
        });
    }

    @Test
    @DisplayName("sans Kerberos : hôte, port 9083 par défaut ; ni utilisateur, ni chemin, ni secret")
    void simple() {
        DataConnection c = metastore();
        c.setUsername("hive");
        c.setPath("/warehouse");
        DataConnections.validate(c);
        assertThat(c.getType()).isEqualTo(DataConnection.HIVE_METASTORE);
        assertThat(c.effectivePort()).isEqualTo(9083);
        assertThat(c.destination()).isEqualTo("hms.example.com:9083");
        assertThat(c.getUsername()).isNull();
        assertThat(c.getPath()).isNull();
        assertThat(c.kerberos()).isFalse();
        DataConnection withSecret = metastore();
        withSecret.setSecretId("mot-de-passe");
        assertInvalid(withSecret, "takes no secret_id without Kerberos");
    }

    @Test
    @DisplayName("Kerberos : KDC et keytab exigés, principal du service hive/_HOST@REALM par défaut")
    void kerberos() {
        DataConnection c = metastore();
        c.setKerberosPrincipal("graal-svc@EXAMPLE.COM");
        assertInvalid(c, "kerberos_kdcs is required");
        c.setKerberosKdcs(List.of("kdc.example.com"));
        assertInvalid(c, "secret_id");
        c.setSecretId("keytab-hms");
        DataConnections.validate(c);
        assertThat(c.kerberos()).isTrue();
        assertThat(c.effectiveServicePrincipal()).isEqualTo("hive/_HOST@EXAMPLE.COM");
    }

    @Test
    @DisplayName("ni port RPC ni datanodes : ce sont des champs de hdfs")
    void hdfsFieldsAreRefused() {
        DataConnection rpc = metastore();
        rpc.setRpcPort(8020);
        assertInvalid(rpc, "neither rpc_port nor datanodes");
        DataConnection datanodes = metastore();
        datanodes.setDatanodes(List.of("dn1.example.com"));
        assertInvalid(datanodes, "neither rpc_port nor datanodes");
    }

    @Test
    @DisplayName("l'egress d'un run qui cite le métastore kerbérisé : le métastore et ses KDC (TCP 88), rien d'autre")
    void runEgress() {
        DataConnection c = metastore();
        c.setKerberosPrincipal("graal-svc@EXAMPLE.COM");
        c.setKerberosKdcs(List.of("kdc.example.com"));
        c.setSecretId("keytab-hms");
        DataConnections.validate(c);
        assertThat(RunConnections.of(List.of(c)).hostPorts()).containsExactlyInAnyOrder("hms.example.com:9083", "kdc.example.com:88");
    }

    @Test
    @DisplayName("catalog_sync : publié (vrai) ou absent (jamais faux) ; réservé au métastore")
    void catalogSync() {
        DataConnection published = metastore();
        published.setCatalogSync(true);
        assertThat(DataConnections.validate(published).getCatalogSync()).isTrue();
        DataConnection off = metastore();
        off.setCatalogSync(false);
        assertThat(DataConnections.validate(off).getCatalogSync()).isNull();
        DataConnection hdfs = new DataConnection();
        hdfs.setName("lac");
        hdfs.setType(DataConnection.HDFS);
        hdfs.setHost("nn.example.com");
        hdfs.setCatalogSync(true);
        assertInvalid(hdfs, "catalog_sync publishes the tables of a hive-metastore connection only");
    }

    @Test
    @DisplayName("hive_version : version majeure 1 à 4 du métastore, vide = absente ; réservée au métastore")
    void hiveVersion() {
        DataConnection four = metastore();
        four.setHiveVersion(" 4 ");
        DataConnection valid = DataConnections.validate(four);
        assertThat(valid.getHiveVersion()).isEqualTo("4");
        assertThat(valid.hive4()).isTrue();
        DataConnection blank = metastore();
        blank.setHiveVersion("");
        assertThat(DataConnections.validate(blank).getHiveVersion()).isNull();
        assertThat(DataConnections.validate(metastore()).hive4()).isFalse();
        DataConnection minor = metastore();
        minor.setHiveVersion("4.0.1");
        assertInvalid(minor, "hive_version must be one of 1, 2, 3, 4");
        DataConnection hdfs = new DataConnection();
        hdfs.setName("lac");
        hdfs.setType(DataConnection.HDFS);
        hdfs.setHost("nn.example.com");
        hdfs.setHiveVersion("4");
        assertInvalid(hdfs, "hive_version is the major version of a hive-metastore connection only");
    }
}
