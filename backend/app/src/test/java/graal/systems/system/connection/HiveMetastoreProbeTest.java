package graal.systems.system.connection;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.ConnectionInspection;
import graal.systems.system.ConnectionTestResult;
import graal.systems.system.DataConnection;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.Container;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * La sonde du métastore Hive (ADR 0106, lot H2a) contre un VRAI métastore Apache Hive 4.0.1 (image officielle, Derby
 * embarqué), peuplé par un HiveServer2 qui le partage ({@code beeline}) : ce que le client Thrift lit est ce que Hive
 * a écrit, pas ce qu'un faux serveur du même auteur aurait encodé. Sans Kerberos (le SASL GSSAPI est éprouvé par
 * {@code HiveMetastoreSaslTest}, contre le serveur SASL du JDK).
 *
 * <p>Sans Docker (CI : la Task {@code graal-maven-verify} n'a qu'un sidecar PostgreSQL), la classe est SAUTÉE.</p>
 */
@org.testcontainers.junit.jupiter.Testcontainers(disabledWithoutDocker = true)
class HiveMetastoreProbeTest {

    static final DockerImageName HIVE = DockerImageName.parse("apache/hive:4.0.1");

    static Network network;
    static GenericContainer<?> metastore;
    static GenericContainer<?> hiveserver;
    static String host;

    @BeforeAll
    static void start() throws Exception {
        // La sonde refuse la boucle locale : une adresse du poste (ouverte par allowed-cidrs), port publié du conteneur.
        host = TestAddresses.reachableIpv4();
        assumeTrue(host != null, "aucune adresse IPv4 hors boucle locale sur ce poste");
        network = Network.newNetwork();
        metastore = new GenericContainer<>(HIVE)
                .withNetwork(network).withNetworkAliases("metastore")
                .withEnv("SERVICE_NAME", "metastore")
                .withExposedPorts(9083)
                .waitingFor(Wait.forListeningPort().withStartupTimeout(Duration.ofMinutes(4)));
        metastore.start();
        hiveserver = new GenericContainer<>(HIVE)
                .withNetwork(network)
                .withEnv("SERVICE_NAME", "hiveserver2")
                .withEnv("IS_RESUME", "true")
                .withEnv("SERVICE_OPTS", "-Dhive.metastore.uris=thrift://metastore:9083")
                .withExposedPorts(10000)
                .waitingFor(Wait.forListeningPort().withStartupTimeout(Duration.ofMinutes(4)));
        hiveserver.start();
        Container.ExecResult created = hiveserver.execInContainer("beeline", "-u", "jdbc:hive2://localhost:10000/", "--silent=true", "-e",
                "CREATE DATABASE ventes; "
                        + "CREATE TABLE ventes.commandes (id INT COMMENT 'identifiant', montant DOUBLE) PARTITIONED BY (jour STRING) STORED AS PARQUET; "
                        + "CREATE TABLE ventes.clients (id INT, nom STRING) STORED AS ORC;");
        assertThat(created.getExitCode()).as(created.getStderr()).isZero();
    }

    @AfterAll
    static void stop() {
        if (hiveserver != null) {
            hiveserver.stop();
        }
        if (metastore != null) {
            metastore.stop();
        }
        if (network != null) {
            network.close();
        }
    }

    private static DataConnection connection() {
        DataConnection c = new DataConnection();
        c.setId("hms");
        c.setType(DataConnection.HIVE_METASTORE);
        c.setHost(host);
        c.setPort(metastore.getMappedPort(9083));
        return c;
    }

    private static HiveMetastoreConnectionProbe probe() {
        HiveMetastoreConnectionProbe probe = new HiveMetastoreConnectionProbe();
        probe.setAllowedCidrs(host + "/32");
        return probe;
    }

    @Test
    @DisplayName("test : le métastore répond, bases comptées")
    void test() {
        ConnectionTestResult result = probe().test(connection(), null);
        assertThat(result.isOk()).as(result.getMessage()).isTrue();
        assertThat(result.getMessage()).contains("Hive metastore reachable", "2 database(s)");
        assertThat(result.getMessage()).as("Hive 4.0 a retiré get_table : le test le signale")
                .endsWith(HiveMetastoreConnectionProbe.SPARK_CLIENT_INCOMPATIBLE);
    }

    @Test
    @DisplayName("test : déclaré 4.x (hive_version 4), le message dit le client 3.1 des runs et le refus de migrate")
    void testDeclaredHive4() {
        DataConnection c = connection();
        c.setHiveVersion("4");
        ConnectionTestResult result = probe().test(c, null);
        assertThat(result.isOk()).as(result.getMessage()).isTrue();
        assertThat(result.getMessage()).contains("2 database(s)").endsWith(HiveMetastoreConnectionProbe.HIVE_4_DECLARED);
    }

    @Test
    @DisplayName("inspection : bases, puis tables d'une base, puis colonnes et partitions d'une table, format Parquet")
    void inspect() {
        assertThat(probe().inspect(connection(), null, null, 10).getObjects())
                .extracting(ConnectionInspection.Entry::getName).containsExactlyInAnyOrder("default", "ventes");
        assertThat(probe().inspect(connection(), null, "ventes", 10).getObjects())
                .extracting(ConnectionInspection.Entry::getName, ConnectionInspection.Entry::getKind)
                .containsExactlyInAnyOrder(org.assertj.core.groups.Tuple.tuple("commandes", "table"),
                        org.assertj.core.groups.Tuple.tuple("clients", "table"));
        ConnectionInspection table = probe().inspect(connection(), null, "ventes/commandes", 10);
        assertThat(table.getFormat()).isEqualTo("parquet");
        assertThat(table.getColumns()).extracting(ConnectionInspection.Column::getName, ConnectionInspection.Column::getType)
                .containsExactly(org.assertj.core.groups.Tuple.tuple("id", "int"), org.assertj.core.groups.Tuple.tuple("montant", "double"),
                        org.assertj.core.groups.Tuple.tuple("jour", "string"));
        assertThat(probe().inspect(connection(), null, "ventes/clients", 10).getFormat()).isEqualTo("orc");
    }

    @Test
    @DisplayName("récolte pour le catalogue (H2b) : toutes les tables, colonnes puis partitions, format, type Trino, DDL repère")
    void harvest() {
        var tables = probe().harvest(connection(), null, 100);
        assertThat(tables).extracting(t -> t.namespace() + "." + t.name()).containsExactlyInAnyOrder("ventes.commandes", "ventes.clients");
        var commandes = tables.stream().filter(t -> t.name().equals("commandes")).findFirst().orElseThrow();
        assertThat(commandes.format()).isEqualTo("parquet");
        assertThat(commandes.metadataLocation()).startsWith("hive-ddl:");
        assertThat(commandes.properties()).containsEntry("hive.partition_keys", "jour");
        assertThat(commandes.columns()).extracting(c -> c.name() + ":" + c.trinoType() + ":" + c.doc())
                .containsExactly("id:integer:identifiant", "montant:double:null", "jour:varchar:partition");
        assertThat(probe().harvest(connection(), null, 1)).as("bornée : max + 1 signale la troncature").hasSize(2);
    }

    @Test
    @DisplayName("une table absente : erreur NOMMÉE du métastore (NoSuchObjectException), pas une panne")
    void missingTable() {
        assertThatThrownBy(() -> probe().inspect(connection(), null, "ventes/absente", 10))
                .hasMessageContaining("Hive metastore error");
    }

    @Test
    @DisplayName("un objet hors forme (chemin, injection) est refusé avant le réseau")
    void badObject() {
        assertThatThrownBy(() -> probe().inspect(connection(), null, "ventes/a/b", 10)).hasMessageContaining("object must be");
        assertThatThrownBy(() -> probe().inspect(connection(), null, "ventes;drop", 10)).hasMessageContaining("object must be");
    }

    @Test
    @DisplayName("hôte hors de la politique de destination (boucle locale, jamais ouvrable) : refusé, rien n'est ouvert")
    void refusedHost() {
        DataConnection loopback = connection();
        loopback.setHost("localhost");
        assertThatThrownBy(() -> probe().test(loopback, null)).hasMessageContaining("not allowed");
    }
}
