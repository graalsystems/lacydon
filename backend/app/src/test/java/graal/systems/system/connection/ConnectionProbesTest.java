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
 * Les sondes SFTP, API REST et WebHDFS (lot L07, F1.3, F1.4, F1.5) contre de vrais serveurs : SFTP
 * dans un conteneur ({@code atmoz/sftp:alpine}, OpenSSH), API REST et WebHDFS servis par le serveur
 * HTTP du JDK sur l'adresse privée du poste (le namenode REDIRIGE la lecture vers un « datanode »,
 * comme Hadoop). Chaque sonde n'ouvre que cette adresse ({@code graal.connections.allowed-cidrs}).
 */
@org.testcontainers.junit.jupiter.Testcontainers(disabledWithoutDocker = true)
class ConnectionProbesTest {

    static final String PASSWORD = "mot-de-passe-de-test";
    static final String TOKEN = "jeton-de-test";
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
        api.createContext("/redirige", exchange -> {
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
     * Le port publié du conteneur est-il joignable par {@link #HOST} (l'adresse du réseau local, la boucle locale
     * étant refusée par la garde de destination) ? Non sous Docker Desktop/WSL quand les ports ne sont publiés que
     * sur 127.0.0.1 (mesuré le 2026-10-26) : le test est alors SAUTÉ, raison dite, au lieu d'échouer sur le poste.
     */
    private static void assumeReachable(int port) {
        try (java.net.Socket s = new java.net.Socket()) {
            s.connect(new java.net.InetSocketAddress(HOST, port), 2_000);
        } catch (java.io.IOException e) {
            org.junit.jupiter.api.Assumptions.abort("port " + port + " du conteneur injoignable par " + HOST
                    + " (Docker ne le publie que sur la boucle locale ?) : " + e.getMessage());
        }
    }

    private static SftpConnectionProbe sftpProbe() {
        SftpConnectionProbe probe = new SftpConnectionProbe();
        probe.setAllowedCidrs(HOST + "/32");
        return probe;
    }

    @Test
    @DisplayName("SFTP : sans empreinte, l'empreinte observée est rendue SANS authentification ; épinglée, tout marche ; autre clé refusée")
    void sftp() {
        assumeReachable(sftp.getMappedPort(22));
        ConnectionTestResult unpinned = sftpProbe().test(sftpConnection(null), "MAUVAIS-MOT-DE-PASSE");
        assertThat(unpinned.isOk()).isFalse();
        assertThat(unpinned.getHostKey()).matches("^SHA256:[A-Za-z0-9+/]{43}$");
        assertThat(unpinned.getMessage()).contains("not pinned").contains("no authentication");

        String pinned = unpinned.getHostKey();
        ConnectionTestResult ok = sftpProbe().test(sftpConnection(pinned), PASSWORD);
        assertThat(ok.isOk()).as(ok.getMessage()).isTrue();
        assertThat(ok.getServer()).contains("OpenSSH");

        ConnectionTestResult wrongPassword = sftpProbe().test(sftpConnection(pinned), "mauvais");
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
    @DisplayName("SFTP : sans l'exception de l'exploitant, l'adresse privée est refusée avant toute connexion")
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
    @DisplayName("API REST : jeton porteur, enregistrements trouvés sous « data » ; 401 rendu comme résultat ; redirection non suivie")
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

        ConnectionTestResult redirect = probe.test(api("none", "/redirige"), null);
        assertThat(redirect.isOk()).as("une redirection n'est pas un succès, et n'est pas suivie").isFalse();
    }

    @Test
    @DisplayName("WebHDFS : liste d'un dossier, puis lecture redirigée vers le datanode (hôte contrôlé) et aperçu")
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

    /** Une adresse du poste ouverte par allowed-cidrs (pas forcément privée : voir {@link TestAddresses}). */
    private static String hostAddress() {
        String address = TestAddresses.reachableIpv4();
        if (address == null) {
            throw new IllegalStateException("aucune adresse IPv4 hors boucle locale sur ce poste");
        }
        return address;
    }
}
