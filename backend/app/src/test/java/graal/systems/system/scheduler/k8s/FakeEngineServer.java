package graal.systems.system.scheduler.k8s;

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

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;

/**
 * Un faux moteur de magasin en HTTPS sur {@code localhost}, avec un certificat de {@link SelfSignedCertificate} — celui
 * que graal-api épingle ({@link DataStoreHttp}, vérification COMPLÈTE). Chaque requête est notée
 * ({@code MÉTHODE chemin?requête corps}) ; la réponse vient de {@code handler}.
 */
final class FakeEngineServer implements AutoCloseable {

    record Request(String method, String path, String body, String authorization, String apiKey) {
        String line() {
            return this.method + " " + this.path + (this.body == null || this.body.isEmpty() ? "" : " " + this.body);
        }
    }

    record Reply(int status, String body) {
    }

    final SelfSignedCertificate certificate = SelfSignedCertificate.generate(List.of("localhost"), Instant.now(), true);
    final List<Request> requests = new CopyOnWriteArrayList<>();
    private final HttpsServer server;

    FakeEngineServer(Function<Request, Reply> handler) throws Exception {
        this.server = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        this.server.setHttpsConfigurator(new HttpsConfigurator(context()));
        this.server.createContext("/", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            String query = exchange.getRequestURI().getRawQuery();
            Request request = new Request(exchange.getRequestMethod(), exchange.getRequestURI().getRawPath() + (query == null ? "" : "?" + query),
                    body, exchange.getRequestHeaders().getFirst("Authorization"), exchange.getRequestHeaders().getFirst("api-key"));
            this.requests.add(request);
            Reply reply = handler.apply(request);
            byte[] bytes = reply.body().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(reply.status(), bytes.length == 0 ? -1 : bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        this.server.start();
    }

    int port() {
        return this.server.getAddress().getPort();
    }

    String base() {
        return "https://localhost:" + port();
    }

    String pem() {
        return this.certificate.certificatePem();
    }

    List<String> lines() {
        return this.requests.stream().map(Request::line).toList();
    }

    private SSLContext context() throws Exception {
        String key = this.certificate.privateKeyPem().replaceAll("-----[A-Z ]+-----", "").replaceAll("\\s", "");
        PrivateKey privateKey = KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode(key)));
        Certificate cert = CertificateFactory.getInstance("X.509")
                .generateCertificate(new ByteArrayInputStream(this.certificate.certificatePem().getBytes(StandardCharsets.US_ASCII)));
        KeyStore store = KeyStore.getInstance("PKCS12");
        store.load(null, null);
        store.setKeyEntry("fake", privateKey, "x".toCharArray(), new Certificate[]{cert});
        KeyManagerFactory keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keys.init(store, "x".toCharArray());
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(keys.getKeyManagers(), null, null);
        return context;
    }

    @Override
    public void close() throws IOException {
        this.server.stop(0);
    }
}
