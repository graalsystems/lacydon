package graal.systems.system.connection;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.DataConnection;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assumptions.assumeThat;

/**
 * Security review of K4 (2026-11-25, minor 5): the second barrier of the HDFS and Hive Metastore probes also
 * covers a connection that designates a Kerberos IDENTITY ({@code kerberos_identity_id}, K2) with no principal
 * and no managed KDC: it never goes out with simple authentication, even if {@code DataConnectionManager} let it
 * through. Proof with a local TCP server (address of the workstation opened by {@code allowed-cidrs}) that
 * COUNTS the connections: the same connection without an identity reaches it (control), with an identity never.
 */
class KerberosIdentityProbeBarrierTest {

    /** A TCP server that accepts and closes right away, counting. */
    private record Counter(ServerSocket socket, AtomicInteger accepted) implements AutoCloseable {

        static Counter start(String host) throws Exception {
            ServerSocket socket = new ServerSocket(0, 50, InetAddress.getByName(host));
            AtomicInteger accepted = new AtomicInteger();
            Thread.ofVirtual().start(() -> {
                while (!socket.isClosed()) {
                    try (Socket s = socket.accept()) {
                        accepted.incrementAndGet();
                    } catch (Exception e) {
                        return;
                    }
                }
            });
            return new Counter(socket, accepted);
        }

        @Override
        public void close() throws Exception {
            this.socket.close();
        }
    }

    private static DataConnection connection(String type, String host, int port, String identity) {
        DataConnection c = new DataConnection();
        c.setId("c-identity");
        c.setType(type);
        c.setHost(host);
        c.setPort(port);
        c.setPath("/data");
        c.setKerberosIdentityId(identity);
        return c;
    }

    @Test
    @DisplayName("HDFS: connection with kerberos_identity_id → no byte to the namenode (test and inspection); without an identity, it is reached")
    void hdfsNeverContactsAnIdentityConnection() throws Exception {
        String host = TestAddresses.reachableIpv4();
        assumeThat(host).as("an IPv4 other than loopback on this workstation").isNotNull();
        try (Counter server = Counter.start(host)) {
            HdfsConnectionProbe probe = new HdfsConnectionProbe();
            probe.setAllowedCidrs(host + "/32");
            int port = server.socket().getLocalPort();

            assertThat(probe.test(connection(DataConnection.HDFS, host, port, "kid-1"), null).isOk()).isFalse();
            try {
                probe.inspect(connection(DataConnection.HDFS, host, port, "kid-1"), null, null, 10);
            } catch (RuntimeException expected) {
                // refused: that is the goal
            }
            assertThat(server.accepted().get()).as("connections with identity").isZero();

            probe.test(connection(DataConnection.HDFS, host, port, null), null);
            assertThat(server.accepted().get()).as("control without identity").isPositive();
        }
    }

    @Test
    @DisplayName("Hive Metastore: connection with kerberos_identity_id → no client opened (test and inspection); without an identity, it is reached")
    void hiveNeverContactsAnIdentityConnection() throws Exception {
        String host = TestAddresses.reachableIpv4();
        assumeThat(host).as("an IPv4 other than loopback on this workstation").isNotNull();
        try (Counter server = Counter.start(host)) {
            HiveMetastoreConnectionProbe probe = new HiveMetastoreConnectionProbe();
            probe.setAllowedCidrs(host + "/32");
            int port = server.socket().getLocalPort();

            assertThat(probe.test(connection(DataConnection.HIVE_METASTORE, host, port, "kid-1"), null).isOk()).isFalse();
            try {
                probe.inspect(connection(DataConnection.HIVE_METASTORE, host, port, "kid-1"), null, null, 10);
            } catch (RuntimeException expected) {
                // refused: that is the goal
            }
            assertThat(server.accepted().get()).as("connections with identity").isZero();

            probe.test(connection(DataConnection.HIVE_METASTORE, host, port, null), null);
            assertThat(server.accepted().get()).as("control without identity").isPositive();
        }
    }
}
