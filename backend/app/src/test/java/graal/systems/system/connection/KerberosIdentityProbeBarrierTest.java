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
 * Revue sécurité de K4 (2026-11-25, mineur 5) : la seconde barrière des sondes HDFS et Hive Metastore couvre aussi une
 * connexion qui désigne une IDENTITÉ Kerberos ({@code kerberos_identity_id}, K2) sans principal ni KDC géré : elle ne part
 * jamais en authentification simple, même si {@code DataConnectionManager} la laissait passer. Preuve par un serveur TCP
 * local (adresse du poste ouverte par {@code allowed-cidrs}) qui COMPTE les connexions : la même connexion sans identité
 * l'atteint (témoin), avec identité jamais.
 */
class KerberosIdentityProbeBarrierTest {

    /** Un serveur TCP qui accepte et referme aussitôt, en comptant. */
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
        c.setId("c-identite");
        c.setType(type);
        c.setHost(host);
        c.setPort(port);
        c.setPath("/data");
        c.setKerberosIdentityId(identity);
        return c;
    }

    @Test
    @DisplayName("HDFS : connexion à kerberos_identity_id → aucun octet vers le namenode (test et inspection) ; sans identité, il est joint")
    void hdfsNeverContactsAnIdentityConnection() throws Exception {
        String host = TestAddresses.reachableIpv4();
        assumeThat(host).as("une IPv4 hors boucle locale sur ce poste").isNotNull();
        try (Counter server = Counter.start(host)) {
            HdfsConnectionProbe probe = new HdfsConnectionProbe();
            probe.setAllowedCidrs(host + "/32");
            int port = server.socket().getLocalPort();

            assertThat(probe.test(connection(DataConnection.HDFS, host, port, "kid-1"), null).isOk()).isFalse();
            try {
                probe.inspect(connection(DataConnection.HDFS, host, port, "kid-1"), null, null, 10);
            } catch (RuntimeException expected) {
                // refusée : c'est le but
            }
            assertThat(server.accepted().get()).as("connexions avec identité").isZero();

            probe.test(connection(DataConnection.HDFS, host, port, null), null);
            assertThat(server.accepted().get()).as("témoin sans identité").isPositive();
        }
    }

    @Test
    @DisplayName("Hive Metastore : connexion à kerberos_identity_id → aucun client ouvert (test et inspection) ; sans identité, il est joint")
    void hiveNeverContactsAnIdentityConnection() throws Exception {
        String host = TestAddresses.reachableIpv4();
        assumeThat(host).as("une IPv4 hors boucle locale sur ce poste").isNotNull();
        try (Counter server = Counter.start(host)) {
            HiveMetastoreConnectionProbe probe = new HiveMetastoreConnectionProbe();
            probe.setAllowedCidrs(host + "/32");
            int port = server.socket().getLocalPort();

            assertThat(probe.test(connection(DataConnection.HIVE_METASTORE, host, port, "kid-1"), null).isOk()).isFalse();
            try {
                probe.inspect(connection(DataConnection.HIVE_METASTORE, host, port, "kid-1"), null, null, 10);
            } catch (RuntimeException expected) {
                // refusée : c'est le but
            }
            assertThat(server.accepted().get()).as("connexions avec identité").isZero();

            probe.test(connection(DataConnection.HIVE_METASTORE, host, port, null), null);
            assertThat(server.accepted().get()).as("témoin sans identité").isPositive();
        }
    }
}
