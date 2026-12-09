package graal.systems.system.sql;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import graal.systems.core.InternalException;
import graal.systems.core.ServiceUnavailableException;
import graal.systems.system.DataWarehouse;
import graal.systems.system.StarburstOptions;
import graal.systems.system.scheduler.k8s.SelfSignedCertificate;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import java.io.ByteArrayInputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.spec.PKCS8EncodedKeySpec;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ADR 0100 (2026-10-30) : le coordinateur d'un moteur dédié est « Ready » (sonde {@code httpGet /v1/info}) avant
 * {@code SERVER STARTED}. graal-api lit {@code "starting"} dans le corps de {@code /v1/info}, par TLS épinglé, et
 * rend 503 {@code DATAWAREHOUSE_STARTING} au lieu d'un 400 « Query failed » tant que le moteur démarre.
 */
class TrinoStartupTest {

    private HttpsServer server;

    @AfterEach
    void stop() {
        if (this.server != null) {
            this.server.stop(0);
        }
    }

    /** Un faux coordinateur HTTPS sur 127.0.0.1, présentant {@code certificate}, dont {@code /v1/info} rend {@code body}. */
    private int coordinator(SelfSignedCertificate certificate, AtomicReference<String> body) throws Exception {
        String keyBase64 = certificate.privateKeyPem().replaceAll("-----[A-Z ]+-----", "").replaceAll("\\s", "");
        PrivateKey key = KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode(keyBase64)));
        Certificate cert = CertificateFactory.getInstance("X.509")
                .generateCertificate(new ByteArrayInputStream(certificate.certificatePem().getBytes(StandardCharsets.US_ASCII)));
        KeyStore store = KeyStore.getInstance("PKCS12");
        store.load(null, null);
        store.setKeyEntry("k", key, "x".toCharArray(), new Certificate[]{cert});
        KeyManagerFactory keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keys.init(store, "x".toCharArray());
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(keys.getKeyManagers(), null, null);
        this.server = HttpsServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        this.server.setHttpsConfigurator(new HttpsConfigurator(context));
        this.server.createContext("/v1/info", exchange -> {
            byte[] bytes = body.get().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        this.server.start();
        return this.server.getAddress().getPort();
    }

    private static String info(boolean starting) {
        return "{\"nodeVersion\":{\"version\":\"482-e.6\"},\"environment\":\"graal\",\"coordinator\":true,\"starting\":" + starting
                + ",\"uptime\":\"3.21s\"}";
    }

    @Test
    @DisplayName("/v1/info lu par TLS épinglé : starting true puis false ; un AUTRE certificat aux mêmes noms → on ne sait pas")
    void probeReadsTheBodyThroughThePinnedCertificate() throws Exception {
        SelfSignedCertificate certificate = SelfSignedCertificate.generate(List.of("localhost"), Instant.now());
        AtomicReference<String> body = new AtomicReference<>(info(true));
        int port = coordinator(certificate, body);

        assertThat(TrinoStartup.probe("localhost", port, certificate.certificatePem(), Duration.ofSeconds(3))).contains(true);
        body.set(info(false));
        assertThat(TrinoStartup.probe("localhost", port, certificate.certificatePem(), Duration.ofSeconds(3))).contains(false);

        SelfSignedCertificate other = SelfSignedCertificate.generate(List.of("localhost"), Instant.now());
        assertThat(TrinoStartup.probe("localhost", port, other.certificatePem(), Duration.ofSeconds(3))).as("certificat non épinglé").isEmpty();
        assertThat(TrinoStartup.probe("127.0.0.1", port, certificate.certificatePem(), Duration.ofSeconds(3))).as("nom hors certificat").isEmpty();
        body.set("{\"coordinator\":true}");
        assertThat(TrinoStartup.probe("localhost", port, certificate.certificatePem(), Duration.ofSeconds(3))).isEmpty();
    }

    @Test
    @DisplayName("un coordinateur muet → on ne sait pas (vide), sans lever")
    void silentCoordinatorIsUnknown() {
        SelfSignedCertificate certificate = SelfSignedCertificate.generate(List.of("localhost"), Instant.now());
        assertThat(TrinoStartup.probe("localhost", 1, certificate.certificatePem(), Duration.ofSeconds(1))).isEmpty();
        assertThat(TrinoStartup.probe("localhost", 1, "", Duration.ofSeconds(1))).isEmpty();
    }

    @Test
    @DisplayName("erreurs de démarrage reconnues par code Trino ou par message ; une erreur de requête ne l'est pas")
    void startupErrors() {
        assertThat(TrinoStartup.isStartupError(new SQLException("Query failed (#q1): Trino server is still initializing", null, 65548))).isTrue();
        assertThat(TrinoStartup.isStartupError(new SQLException("Query failed (#q2): No nodes available to run query", null, 65541))).isTrue();
        assertThat(TrinoStartup.isStartupError(new SQLException("Query failed (#q3): something", null, 0,
                new RuntimeException("SERVER_STARTING_UP")))).isTrue();
        assertThat(TrinoStartup.isStartupError(new SQLException("Query failed (#q4): line 1:8: Column 'x' cannot be resolved", "42000", 47))).isFalse();
        assertThat(TrinoStartup.startingOf(info(true))).contains(true);
        assertThat(TrinoStartup.startingOf("{\"starting\" : false}")).contains(false);
        assertThat(TrinoStartup.startingOf(null)).isEqualTo(Optional.empty());
    }

    @Test
    @DisplayName("la requête sur un moteur dédié qui démarre → 503 DATAWAREHOUSE_STARTING (Retry-After 10) ; une vraie erreur reste un 400 nommé")
    void dedicatedFailures() {
        JdbcDataWarehouseSqlAdapter adapter = new JdbcDataWarehouseSqlAdapter("", "", "", "iceberg", "", "graal-api", "trino", 30);
        DataWarehouse dw = new DataWarehouse();
        dw.setId("11111111-2222-4333-8444-555555555555");
        dw.setType("managed");
        dw.setInfrastructureId("infra-1");
        dw.setOptions(new StarburstOptions());

        RuntimeException starting = adapter.dedicatedFailure(dw, new SQLException("Query failed (#q1): Trino server is still initializing", null, 65548));
        assertThat(starting).isInstanceOf(ServiceUnavailableException.class);
        assertThat(((ServiceUnavailableException) starting).getRetryAfterSeconds()).isEqualTo(10);
        assertThat(((ServiceUnavailableException) starting).getError().getCode()).isEqualTo("DATAWAREHOUSE_STARTING");

        // sans certificat sur la ligne, la sonde ne part pas : l'échec ordinaire
        RuntimeException failed = adapter.dedicatedFailure(dw, new SQLException("Query failed (#q4): Column 'x' cannot be resolved", "42000", 47));
        assertThat(failed).isInstanceOf(InternalException.class).isNotInstanceOf(ServiceUnavailableException.class);
        assertThat(((InternalException) failed).getError().getCode()).isEqualTo("DATAWAREHOUSE_QUERY_FAILED");
        assertThat(adapter.engineStarting(dw).block()).isFalse();
    }
}
