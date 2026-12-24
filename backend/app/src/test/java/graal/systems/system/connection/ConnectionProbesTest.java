package graal.systems.system.connection;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.sun.net.httpserver.HttpServer;
import graal.systems.core.InternalException;
import graal.systems.system.ConnectionInspection;
import graal.systems.system.ConnectionTestResult;
import graal.systems.system.DataConnection;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.Transferable;
import org.testcontainers.utility.DockerImageName;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The SFTP, REST API and WebHDFS probes (lot L07, F1.3, F1.4, F1.5) against real servers: SFTP
 * in a container ({@code atmoz/sftp:alpine}, OpenSSH), REST API and WebHDFS served by the JDK's
 * HTTP server on the workstation's private address (the namenode REDIRECTS reads to a "datanode",
 * like Hadoop). Each probe only opens that address ({@code graal.connections.allowed-cidrs}).
 */
@org.testcontainers.junit.jupiter.Testcontainers(disabledWithoutDocker = true)
class ConnectionProbesTest {

    static final String PASSWORD = "test-password";
    static final String TOKEN = "test-token";
    static final String HOST = hostAddress();

    static GenericContainer<?> sftp;
    static HttpServer api;
    static HttpServer namenode;
    static HttpServer datanode;
    static final AtomicReference<String> lastAuthorization = new AtomicReference<>();

    @BeforeAll
    static void start() throws Exception {
        byte[] csv = ConnectionProbesTest.class.getResourceAsStream("/connections/airline.csv").readAllBytes();
        byte[] sas = ConnectionProbesTest.class.getResourceAsStream("/connections/airline.sas7bdat").readAllBytes();
        sftp = new GenericContainer<>(DockerImageName.parse("atmoz/sftp:alpine"))
                .withCommand("graal:" + PASSWORD + ":1001")
                .withCopyToContainer(Transferable.of(csv), "/home/graal/data/airline.csv")
                .withCopyToContainer(Transferable.of(sas), "/home/graal/data/airline.sas7bdat")
                .withExposedPorts(22)
                .waitingFor(Wait.forListeningPort());
        sftp.start();

        InetAddress bind = InetAddress.getByName(HOST);
        api = HttpServer.create(new InetSocketAddress(bind, 0), 0);
        api.createContext("/v1/articles", exchange -> {
            lastAuthorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            if (!("Bearer " + TOKEN).equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                send(exchange, 401, "{}");
                return;
            }
            send(exchange, 200, "{\"data\":[{\"id\":1,\"nom\":\"stylo\"},{\"id\":2,\"nom\":\"cahier\"}],\"next\":null}");
        });
        api.createContext("/redirects", exchange -> {
            exchange.getResponseHeaders().set("Location", "http://evil.example/");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        api.start();

        datanode = HttpServer.create(new InetSocketAddress(bind, 0), 0);
        datanode.createContext("/webhdfs/v1/data/ventes.csv", exchange -> send(exchange, 200, "id,nom\n1,stylo\n2,cahier\n"));
        datanode.start();
        namenode = HttpServer.create(new InetSocketAddress(bind, 0), 0);
        namenode.createContext("/webhdfs/v1/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            String op = exchange.getRequestURI().getQuery();
            if (op.contains("op=GETFILESTATUS")) {
                boolean file = path.endsWith(".csv");
                send(exchange, 200, "{\"FileStatus\":{\"type\":\"" + (file ? "FILE" : "DIRECTORY") + "\",\"length\":" + (file ? 24 : 0) + "}}");
            } else if (op.contains("op=LISTSTATUS")) {
                send(exchange, 200, "{\"FileStatuses\":{\"FileStatus\":[{\"pathSuffix\":\"ventes.csv\",\"type\":\"FILE\",\"length\":24},"
                        + "{\"pathSuffix\":\"archives\",\"type\":\"DIRECTORY\",\"length\":0}]}}");
            } else if (op.contains("op=OPEN")) {
                exchange.getResponseHeaders().set("Location", "http://" + HOST + ":" + datanode.getAddress().getPort() + path + "?op=OPEN");
                exchange.sendResponseHeaders(307, -1);
                exchange.close();
            } else {
                send(exchange, 400, "{}");
            }
        });
        namenode.start();
    }

    @AfterAll
    static void stop() {
        if (sftp != null) {
            sftp.stop();
        }
        for (HttpServer s : new HttpServer[]{api, namenode, datanode}) {
            if (s != null) {
                s.stop(0);
            }
        }
    }

    private static void send(com.sun.net.httpserver.HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private static DataConnection sftpConnection(String hostKey) {
        DataConnection c = new DataConnection();
        c.setId("c-sftp");
        c.setType(DataConnection.SFTP);
        c.setHost(HOST);
        c.setPort(sftp.getMappedPort(22));
        c.setUsername("graal");
        c.setPath("/data");
        c.setHostKey(hostKey);
        return c;
    }

    /**
     * Is the container's published port reachable through {@link #HOST} (the local network address, the loopback
     * being refused by the destination guard)? Not under Docker Desktop/WSL when ports are only published on
     * 127.0.0.1 (measured on 2026-10-26): the test is then SKIPPED, with the reason stated, instead of failing on the
     * workstation.
     */
    private static void assumeReachable(int port) {
        try (java.net.Socket s = new java.net.Socket()) {
            s.connect(new java.net.InetSocketAddress(HOST, port), 2_000);
        } catch (java.io.IOException e) {
            org.junit.jupiter.api.Assumptions.abort("port " + port + " of the container unreachable through " + HOST
                    + " (does Docker only publish it on loopback?): " + e.getMessage());
        }
    }

    private static SftpConnectionProbe sftpProbe() {
        SftpConnectionProbe probe = new SftpConnectionProbe();
        probe.setAllowedCidrs(HOST + "/32");
        return probe;
    }

    @Test
    @DisplayName("SFTP: without a fingerprint, the observed fingerprint is returned WITHOUT authentication; pinned, everything works; other key refused")
    void sftp() {
        assumeReachable(sftp.getMappedPort(22));
        ConnectionTestResult unpinned = sftpProbe().test(sftpConnection(null), "BAD-PASSWORD");
        assertThat(unpinned.isOk()).isFalse();
        assertThat(unpinned.getHostKey()).matches("^SHA256:[A-Za-z0-9+/]{43}$");
        assertThat(unpinned.getMessage()).contains("not pinned").contains("no authentication");

        String pinned = unpinned.getHostKey();
        ConnectionTestResult ok = sftpProbe().test(sftpConnection(pinned), PASSWORD);
        assertThat(ok.isOk()).as(ok.getMessage()).isTrue();
        assertThat(ok.getServer()).contains("OpenSSH");

        ConnectionTestResult wrongPassword = sftpProbe().test(sftpConnection(pinned), "bad");
        assertThat(wrongPassword.isOk()).isFalse();
        assertThat(wrongPassword.getMessage()).isEqualTo("authentication failed");

        String other = "SHA256:" + "A".repeat(43);
        ConnectionTestResult mismatch = sftpProbe().test(sftpConnection(other), PASSWORD);
        assertThat(mismatch.isOk()).isFalse();
        assertThat(mismatch.getMessage()).contains("mismatch");
        assertThat(mismatch.getHostKey()).isEqualTo(pinned);

        ConnectionInspection listing = sftpProbe().inspect(sftpConnection(pinned), PASSWORD, null, 20);
        assertThat(listing.getObjects()).extracting(ConnectionInspection.Entry::getName).contains("airline.csv", "airline.sas7bdat");
        ConnectionInspection csv = sftpProbe().inspect(sftpConnection(pinned), PASSWORD, "airline.csv", 3);
        assertThat(csv.getColumns()).extracting(ConnectionInspection.Column::getName).containsExactly("YEAR", "Y", "W", "R", "L", "K");
        assertThat(csv.getColumns().get(0).getType()).isEqualTo("double");
        assertThat(csv.getRows()).hasSize(3);
        ConnectionInspection sas = sftpProbe().inspect(sftpConnection(pinned), PASSWORD, "airline.sas7bdat", 2);
        assertThat(sas.getFormat()).isEqualTo("sas7bdat");
        assertThat(sas.getRows()).hasSize(2);
    }

    @Test
    @DisplayName("SFTP: without the operator's exception, the private address is refused before any connection")
    void sftpPrivateAddressRefusedByDefault() {
        assertThatThrownBy(() -> new SftpConnectionProbe().test(sftpConnection(null), PASSWORD))
                .isInstanceOf(InternalException.class)
                .satisfies(e -> assertThat(((InternalException) e).getError().getCode()).isEqualTo("CONNECTION_INVALID"));
    }

    private static DataConnection api(String auth, String path) {
        DataConnection c = new DataConnection();
        c.setId("c-http");
        c.setType(DataConnection.HTTP);
        c.setBaseUrl("http://" + HOST + ":" + api.getAddress().getPort());
        c.setAuthType(auth);
        c.setPath(path);
        return c;
    }

    @Test
    @DisplayName("REST API: bearer token, records found under “data”; 401 returned as a result; redirect not followed")
    void http() {
        HttpConnectionProbe probe = new HttpConnectionProbe();
        probe.setAllowedCidrs(HOST + "/32");
        ConnectionTestResult ok = probe.test(api("bearer", "/v1/articles"), TOKEN);
        assertThat(ok.isOk()).as(ok.getMessage()).isTrue();
        assertThat(lastAuthorization.get()).isEqualTo("Bearer " + TOKEN);
        ConnectionTestResult refused = probe.test(api("bearer", "/v1/articles"), "faux");
        assertThat(refused.isOk()).isFalse();
        assertThat(refused.getMessage()).contains("401");

        ConnectionInspection preview = probe.inspect(api("bearer", "/v1/articles"), TOKEN, null, 10);
        assertThat(preview.getColumns()).extracting(ConnectionInspection.Column::getName).containsExactly("id", "nom");
        assertThat(preview.getRows()).hasSize(2);

        ConnectionTestResult redirect = probe.test(api("none", "/redirects"), null);
        assertThat(redirect.isOk()).as("a redirect is not a success, and is not followed").isFalse();
    }

    @Test
    @DisplayName("WebHDFS: listing of a folder, then read redirected to the datanode (checked host) and preview")
    void webhdfs() {
        HdfsConnectionProbe probe = new HdfsConnectionProbe();
        probe.setAllowedCidrs(HOST + "/32");
        DataConnection c = new DataConnection();
        c.setId("c-hdfs");
        c.setType(DataConnection.HDFS);
        c.setHost(HOST);
        c.setPort(namenode.getAddress().getPort());
        c.setUsername("graal");
        c.setPath("/data");
        assertThat(probe.test(c, null).isOk()).isTrue();
        ConnectionInspection listing = probe.inspect(c, null, null, 10);
        assertThat(listing.getObjects()).extracting(ConnectionInspection.Entry::getName).containsExactly("ventes.csv", "archives");
        assertThat(listing.getObjects()).extracting(ConnectionInspection.Entry::getKind).containsExactly("file", "directory");
        ConnectionInspection csv = probe.inspect(c, null, "ventes.csv", 10);
        assertThat(csv.getColumns()).extracting(ConnectionInspection.Column::getName).containsExactly("id", "nom");
        assertThat(csv.getRows()).containsExactly(List.of("1", "stylo"), List.of("2", "cahier"));
    }

    /** An address of the workstation opened by allowed-cidrs (not necessarily private: see {@link TestAddresses}). */
    private static String hostAddress() {
        String address = TestAddresses.reachableIpv4();
        if (address == null) {
            throw new IllegalStateException("no IPv4 address other than loopback on this workstation");
        }
        return address;
    }
}
