package graal.systems.system.sql;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.InternalException;
import graal.systems.core.net.DestinationPolicy;
import graal.systems.system.ExternalDataWarehouseOptions;
import graal.systems.system.SqlServerOptions;
import graal.systems.system.SynapseOptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * What a HOSTILE (or simply Azure) SQL Server can ask of mssql-jdbc: to go to another server (routing token of the
 * login answer). A fake TDS server answers the real driver; a second port counts who comes.
 */
class SqlServerRoutingTest {

    private static final String HOST = hostAddress();

    @Test
    @DisplayName("routed to an internal address or name: graal-api never dials it")
    void routedToAnInternalAddress() throws Exception {
        for (String target : new String[]{"127.0.0.1", "localhost"}) {
            try (Counter trap = new Counter("127.0.0.1");
                 FakeServer server = new FakeServer(target, trap.port())) {
                assertUnavailable(server, new SqlServerOptions());
                assertThat(server.logins).as(target).hasValueGreaterThan(0);
                assertThat(trap.visits()).as(target).isZero();
            }
        }
    }

    @Test
    @DisplayName("routed to an address the rule allows: followed, as Azure SQL needs")
    void routedToAnAllowedAddress() throws Exception {
        try (Counter next = new Counter(HOST);
             FakeServer server = new FakeServer(HOST, next.port())) {
            assertUnavailable(server, new SqlServerOptions());
            assertThat(next.visits()).isPositive();
        }
    }

    @Test
    @DisplayName("routed to a name with an internal address among two: that address is never dialed")
    void routedToANameWithTwoAddresses(@TempDir Path dir) throws Exception {
        // A name of our own needs the JVM's hosts file, read once when InetAddress loads: another JVM.
        Path hosts = Files.writeString(dir.resolve("hosts"), "127.0.0.1 two.graal.test\n" + HOST + " two.graal.test\n");
        try (Counter trap = new Counter("127.0.0.1");
             FakeServer server = new FakeServer("two.graal.test", trap.port())) {
            refusedInAnotherJvm(hosts, HOST, server.port(), HOST + "/32");
            assertThat(server.logins).hasValueGreaterThan(0);
            assertThat(trap.visits()).isZero();
        }
    }

    @Test
    @DisplayName("a declared name with two addresses, the first one dead: the driver goes on to the second")
    void declaredNameWithTwoAddresses(@TempDir Path dir) throws Exception {
        // 255.255.255.255: nobody can be there, the connection fails at once.
        Path hosts = Files.writeString(dir.resolve("hosts"), "255.255.255.255 two.graal.test\n" + HOST + " two.graal.test\n");
        try (Counter next = new Counter(HOST);
             FakeServer server = new FakeServer(HOST, next.port())) {
            refusedInAnotherJvm(hosts, "two.graal.test", server.port(), HOST + "/32,255.255.255.255/32");
            assertThat(server.logins).hasValueGreaterThan(0);
        }
    }

    /** {@link Client} with these names; the fake server never accepts a login, so it ends in a refusal. */
    private static void refusedInAnotherJvm(Path hosts, String host, int port, String allowed) throws Exception {
        Path log = hosts.resolveSibling("client.log");
        Process client = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Djdk.net.hosts.file=" + hosts, "-cp", System.getProperty("java.class.path"),
                Client.class.getName(), host, Integer.toString(port), allowed)
                .redirectErrorStream(true).redirectOutput(log.toFile()).start();
        assertThat(client.waitFor(90, TimeUnit.SECONDS)).isTrue();
        assertThat(client.exitValue()).as(Files.readString(log)).isZero();
    }

    @Test
    @DisplayName("SQL Server and Synapse: the driver is given the guarded factory; parallel dialing off where it would not ask it")
    void everyConnectionIsGuarded() {
        for (ExternalDataWarehouseOptions options : List.of(new SqlServerOptions(), new SynapseOptions())) {
            options.setHost("db.example");
            options.setPort(1433);
            options.setDatabase("db");
            Properties given = given(options);
            assertThat(given.getProperty("socketFactoryClass")).isEqualTo(GuardedSocketFactory.class.getName());
            assertThat(given).doesNotContainKeys("transparentNetworkIPResolution", "multiSubnetFailover");
            // Forgotten once the connection is open: no factory can be made with that key again.
            assertThatThrownBy(() -> new GuardedSocketFactory(given.getProperty("socketFactoryConstructorArg")))
                    .isInstanceOf(IllegalStateException.class);
            // The driver opens channels by itself on the JVMs of this vendor.
            String vendor = System.setProperty("java.vendor", "IBM Corporation");
            try {
                assertThat(given(options)).containsEntry("transparentNetworkIPResolution", "false").containsEntry("multiSubnetFailover", "false");
            } finally {
                System.setProperty("java.vendor", vendor);
            }
        }
    }

    private static Properties given(ExternalDataWarehouseOptions options) {
        Properties[] given = new Properties[1];
        ExternalJdbc.connect("dw-1", options, "u", "p",
                name -> new InetAddress[]{InetAddress.getByName("203.0.113.7")}, (url, properties) -> {
                    given[0] = properties;
                    return null;
                });
        return given[0];
    }

    /** The client of the names with two addresses, in its own JVM. */
    static final class Client {
        public static void main(String[] args) throws Exception {
            SqlServerOptions options = new SqlServerOptions();
            options.setPort(Integer.parseInt(args[1]));
            if (InetAddress.getAllByName("two.graal.test").length != 2) {
                System.exit(2);
            }
            connect(args[0], options, args[2]);
            System.exit(3); // connected: the fake server never accepts a login
        }

        private static void connect(String host, SqlServerOptions options, String allowed) {
            options.setHost(host);
            options.setDatabase("db");
            options.setSslMode("disable");
            try {
                ExternalJdbc.connect("dw-1", options, "u", "xxxxxxxx",
                        name -> InetAddress.getAllByName(name), ExternalJdbc.DRIVER_MANAGER, DestinationPolicy.of(allowed));
            } catch (InternalException e) {
                System.exit(0);
            }
        }
    }

    private static void assertUnavailable(FakeServer server, ExternalDataWarehouseOptions options) {
        options.setHost(HOST);
        options.setPort(server.port());
        options.setDatabase("db");
        options.setSslMode("disable"); // the fake server speaks no TLS
        ExternalJdbc.Resolver resolver = name -> InetAddress.getAllByName(name);
        assertThatThrownBy(() -> ExternalJdbc.connect("dw-1", options, "u", "xxxxxxxx", resolver,
                ExternalJdbc.DRIVER_MANAGER, DestinationPolicy.of(HOST + "/32")))
                .isInstanceOf(InternalException.class);
    }

    /** Counts who connects to one port. */
    private static final class Counter implements AutoCloseable {
        private final ServerSocket socket;
        private final AtomicInteger visits = new AtomicInteger();

        Counter(String address) throws IOException {
            this.socket = new ServerSocket(0, 50, InetAddress.getByName(address));
            Thread.ofVirtual().start(() -> {
                while (!this.socket.isClosed()) {
                    try (Socket visitor = this.socket.accept()) {
                        this.visits.incrementAndGet();
                    } catch (IOException e) {
                        return;
                    }
                }
            });
        }

        int port() {
            return this.socket.getLocalPort();
        }

        int visits() throws InterruptedException {
            Thread.sleep(300);
            return this.visits.get();
        }

        @Override
        public void close() throws IOException {
            this.socket.close();
        }
    }

    /** Enough TDS to route: PRELOGIN answered without encryption, LOGIN7 with the routing token. */
    private static final class FakeServer implements AutoCloseable {
        private final ServerSocket socket;
        private final AtomicInteger logins = new AtomicInteger();

        FakeServer(String routedHost, int routedPort) throws IOException {
            this.socket = new ServerSocket(0, 50, InetAddress.getByName(HOST));
            Thread.ofVirtual().start(() -> {
                while (!this.socket.isClosed()) {
                    try (Socket client = this.socket.accept()) {
                        DataInputStream in = new DataInputStream(client.getInputStream());
                        read(in);
                        send(client.getOutputStream(), prelogin());
                        read(in);
                        this.logins.incrementAndGet();
                        send(client.getOutputStream(), routing(routedHost, routedPort));
                        in.read(); // the driver closes first
                    } catch (IOException e) {
                        // The next connection.
                    }
                }
            });
        }

        int port() {
            return this.socket.getLocalPort();
        }

        @Override
        public void close() throws IOException {
            this.socket.close();
        }

        /** One TDS message: packets until the one whose status says end of message. */
        private static void read(DataInputStream in) throws IOException {
            int status;
            do {
                in.readUnsignedByte();
                status = in.readUnsignedByte();
                int length = in.readUnsignedShort();
                in.readFully(new byte[length - 4]);
            } while ((status & 1) == 0);
        }

        private static void send(OutputStream out, byte[] body) throws IOException {
            int length = body.length + 8;
            out.write(new byte[]{0x04, 0x01, (byte) (length >> 8), (byte) length, 0, 0, 1, 0});
            out.write(body);
            out.flush();
        }

        private static byte[] prelogin() {
            // VERSION at 11 (6 bytes), ENCRYPTION at 17 (1 byte: ENCRYPT_NOT_SUP), terminator.
            return new byte[]{0, 0, 11, 0, 6, 1, 0, 17, 0, 1, (byte) 0xFF, 16, 0, 0, 0, 0, 0, 2};
        }

        private static byte[] routing(String host, int port) throws IOException {
            ByteArrayOutputStream data = new ByteArrayOutputStream();
            data.write(0); // TCP
            little(data, port);
            little(data, host.length());
            data.write(host.getBytes(StandardCharsets.UTF_16LE));

            ByteArrayOutputStream body = new ByteArrayOutputStream();
            // LOGINACK
            String name = "Microsoft SQL Server";
            body.write(0xAD);
            little(body, 1 + 4 + 1 + 2 * name.length() + 4);
            body.write(new byte[]{1, 0x74, 0, 0, 4, (byte) name.length()});
            body.write(name.getBytes(StandardCharsets.UTF_16LE));
            body.write(new byte[]{16, 0, 0, 0});
            // ENVCHANGE 20: new value = routing data, old value empty.
            body.write(0xE3);
            little(body, 1 + 2 + data.size() + 2);
            body.write(20);
            little(body, data.size());
            body.write(data.toByteArray());
            little(body, 0);
            // DONE
            body.write(0xFD);
            body.write(new byte[12]);
            return body.toByteArray();
        }

        private static void little(OutputStream out, int value) throws IOException {
            out.write(value & 0xFF);
            out.write(value >> 8 & 0xFF);
        }
    }

    private static String hostAddress() {
        try {
            for (NetworkInterface nic : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!nic.isUp() || nic.isLoopback() || nic.isVirtual()) {
                    continue;
                }
                for (InetAddress a : Collections.list(nic.getInetAddresses())) {
                    if (a instanceof Inet4Address && a.isSiteLocalAddress()) {
                        return a.getHostAddress();
                    }
                }
            }
        } catch (SocketException e) {
            throw new IllegalStateException(e);
        }
        throw new IllegalStateException("no private IPv4 address on this workstation");
    }
}
