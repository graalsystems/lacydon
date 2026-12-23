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
 * The probe against a REAL Apache Hive 3.1.3 metastore (that of the targeted CDP/HDP fleets, and of the ADR 0105
 * bench): it still serves {@code get_table}, which the Hive 2.3.9 client of Spark 3.5 calls — the test carries NO
 * warning. The 4.0.1 counterpart, which removed it, is {@link HiveMetastoreProbeTest#test()}.
 *
 * <p>Without Docker, the class is SKIPPED.</p>
 */
@org.testcontainers.junit.jupiter.Testcontainers(disabledWithoutDocker = true)
class HiveMetastore3ProbeTest {

    static final DockerImageName HIVE_3 = DockerImageName.parse("apache/hive:3.1.3");

    static GenericContainer<?> metastore;
    static String host;

    @BeforeAll
    static void start() {
        host = TestAddresses.reachableIpv4();
        assumeTrue(host != null, "no IPv4 address other than loopback on this workstation");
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
    @DisplayName("Hive 3.1.3: the metastore answers, serves get_table, and the test reports nothing")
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
