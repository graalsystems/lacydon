package graal.systems.system.connection;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.ConnectionTestResult;
import graal.systems.system.DataConnection;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * La sonde contre un VRAI métastore Apache Hive 3.1.3 (celui des parcs CDP/HDP visés, et du banc de l'ADR 0105) : il
 * sert encore {@code get_table}, que le client Hive 2.3.9 de Spark 3.5 appelle — le test ne porte AUCUN avertissement.
 * Le pendant 4.0.1, qui l'a retiré, est {@link HiveMetastoreProbeTest#test()}.
 *
 * <p>Sans Docker, la classe est SAUTÉE.</p>
 */
@org.testcontainers.junit.jupiter.Testcontainers(disabledWithoutDocker = true)
class HiveMetastore3ProbeTest {

    static final DockerImageName HIVE_3 = DockerImageName.parse("apache/hive:3.1.3");

    static GenericContainer<?> metastore;
    static String host;

    @BeforeAll
    static void start() {
        host = TestAddresses.reachableIpv4();
        assumeTrue(host != null, "aucune adresse IPv4 hors boucle locale sur ce poste");
        metastore = new GenericContainer<>(HIVE_3)
                .withEnv("SERVICE_NAME", "metastore")
                .withExposedPorts(9083)
                .waitingFor(Wait.forListeningPort().withStartupTimeout(Duration.ofMinutes(4)));
        metastore.start();
    }

    @AfterAll
    static void stop() {
        if (metastore != null) {
            metastore.stop();
        }
    }

    @Test
    @DisplayName("Hive 3.1.3 : le métastore répond, sert get_table, et le test ne signale rien")
    void test() {
        DataConnection c = new DataConnection();
        c.setId("hms3");
        c.setType(DataConnection.HIVE_METASTORE);
        c.setHost(host);
        c.setPort(metastore.getMappedPort(9083));
        HiveMetastoreConnectionProbe probe = new HiveMetastoreConnectionProbe();
        probe.setAllowedCidrs(host + "/32");

        ConnectionTestResult result = probe.test(c, null);

        assertThat(result.isOk()).as(result.getMessage()).isTrue();
        assertThat(result.getMessage()).contains("Hive metastore reachable", "1 database(s)")
                .doesNotContain("warning");
    }
}
