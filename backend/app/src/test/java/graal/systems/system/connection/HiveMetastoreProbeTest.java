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
 * The Hive metastore probe (ADR 0106, lot H2a) against a REAL Apache Hive 4.0.1 metastore (official image,
 * embedded Derby), populated by a HiveServer2 that shares it ({@code beeline}): what the Thrift client reads is
 * what Hive wrote, not what a fake server by the same author would have encoded. Without Kerberos (SASL GSSAPI is
 * exercised by {@code HiveMetastoreSaslTest}, against the JDK's SASL server).
 *
 * <p>Without Docker (CI: the {@code graal-maven-verify} Task only has a PostgreSQL sidecar), the class is
 * SKIPPED.</p>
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
        // The probe refuses the loopback: an address of the workstation (opened by allowed-cidrs), published container
        // port.
        host = TestAddresses.reachableIpv4();
        assumeTrue(host != null, "no IPv4 address other than loopback on this workstation");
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
                        + "CREATE TABLE ventes.orders (id INT COMMENT 'identifier', amount DOUBLE) PARTITIONED BY (day STRING) STORED AS PARQUET; "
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
    @DisplayName("test: the metastore answers, databases counted")
    void test() {
        ConnectionTestResult result = probe().test(connection(), null);
        assertThat(result.isOk()).as(result.getMessage()).isTrue();
        assertThat(result.getMessage()).contains("Hive metastore reachable", "2 database(s)");
        assertThat(result.getMessage()).as("Hive 4.0 removed get_table: the test reports it")
                .endsWith(HiveMetastoreConnectionProbe.SPARK_CLIENT_INCOMPATIBLE);
    }

    @Test
    @DisplayName("test: declared 4.x (hive_version 4), the message mentions the 3.1 client of the runs and the refusal of migrate")
    void testDeclaredHive4() {
        DataConnection c = connection();
        c.setHiveVersion("4");
        ConnectionTestResult result = probe().test(c, null);
        assertThat(result.isOk()).as(result.getMessage()).isTrue();
        assertThat(result.getMessage()).contains("2 database(s)").endsWith(HiveMetastoreConnectionProbe.HIVE_4_DECLARED);
    }

    @Test
    @DisplayName("inspection: databases, then tables of a database, then columns and partitions of a table, Parquet format")
    void inspect() {
        assertThat(probe().inspect(connection(), null, null, 10).getObjects())
                .extracting(ConnectionInspection.Entry::getName).containsExactlyInAnyOrder("default", "ventes");
        assertThat(probe().inspect(connection(), null, "ventes", 10).getObjects())
                .extracting(ConnectionInspection.Entry::getName, ConnectionInspection.Entry::getKind)
                .containsExactlyInAnyOrder(org.assertj.core.groups.Tuple.tuple("orders", "table"),
                        org.assertj.core.groups.Tuple.tuple("clients", "table"));
        ConnectionInspection table = probe().inspect(connection(), null, "ventes/orders", 10);
        assertThat(table.getFormat()).isEqualTo("parquet");
        assertThat(table.getColumns()).extracting(ConnectionInspection.Column::getName, ConnectionInspection.Column::getType)
                .containsExactly(org.assertj.core.groups.Tuple.tuple("id", "int"), org.assertj.core.groups.Tuple.tuple("amount", "double"),
                        org.assertj.core.groups.Tuple.tuple("day", "string"));
        assertThat(probe().inspect(connection(), null, "ventes/clients", 10).getFormat()).isEqualTo("orc");
    }

    @Test
    @DisplayName("harvest for the catalog (H2b): all tables, columns then partitions, format, Trino type, marker DDL")
    void harvest() {
        var tables = probe().harvest(connection(), null, 100);
        assertThat(tables).extracting(t -> t.namespace() + "." + t.name()).containsExactlyInAnyOrder("ventes.orders", "ventes.clients");
        var commands = tables.stream().filter(t -> t.name().equals("orders")).findFirst().orElseThrow();
        assertThat(commands.format()).isEqualTo("parquet");
        assertThat(commands.metadataLocation()).startsWith("hive-ddl:");
        assertThat(commands.properties()).containsEntry("hive.partition_keys", "day");
        assertThat(commands.columns()).extracting(c -> c.name() + ":" + c.trinoType() + ":" + c.doc())
                .containsExactly("id:integer:identifier", "amount:double:null", "day:varchar:partition");
        assertThat(probe().harvest(connection(), null, 1)).as("bounded: max + 1 signals truncation").hasSize(2);
    }

    @Test
    @DisplayName("an absent table: EXPLICIT metastore error (NoSuchObjectException), not an outage")
    void missingTable() {
        assertThatThrownBy(() -> probe().inspect(connection(), null, "ventes/absent", 10))
                .hasMessageContaining("Hive metastore error");
    }

    @Test
    @DisplayName("a malformed object (path, injection) is refused before the network")
    void badObject() {
        assertThatThrownBy(() -> probe().inspect(connection(), null, "ventes/a/b", 10)).hasMessageContaining("object must be");
        assertThatThrownBy(() -> probe().inspect(connection(), null, "ventes;drop", 10)).hasMessageContaining("object must be");
    }

    @Test
    @DisplayName("host outside the destination policy (loopback, never openable): refused, nothing is opened")
    void refusedHost() {
        DataConnection loopback = connection();
        loopback.setHost("localhost");
        assertThatThrownBy(() -> probe().test(loopback, null)).hasMessageContaining("not allowed");
    }
}
