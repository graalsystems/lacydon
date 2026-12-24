package graal.systems.system.sql;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.apache.commons.lang3.StringUtils;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.TrustManagerFactory;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A dedicated SQL engine (Trino, Starburst — ADR 0100) that is STARTING (2026-10-30).
 *
 * <p>Measured on dev: the coordinator's readiness probe ({@code httpGet /v1/info}) passes before
 * {@code SERVER STARTED} — {@code /v1/info} answers 200 as soon as the HTTP server listens, with {@code
 * "starting":true} in the body. An {@code httpGet} probe does not read the body, and the SEP image has neither
 * curl nor grep for an {@code exec} probe. For ~30 s, the pod is "Ready", the warehouse "running", and every
 * query failed with 400 {@code DATAWAREHOUSE_QUERY_FAILED}. graal-api therefore reads the body of {@code
 * /v1/info} itself (PUBLIC Trino resource, no credentials are sent) through the TLS client pinned on the
 * warehouse's certificate, like JDBC.</p>
 */
final class TrinoStartup {

    /** Trino's {@code StandardErrorCode}: {@code NO_NODES_AVAILABLE} (65541) and {@code SERVER_STARTING_UP} (65548). */
    static final Set<Integer> STARTUP_ERROR_CODES = Set.of(65541, 65548);

    /** How long the client is advised to wait before retrying ({@code Retry-After}). */
    static final int RETRY_AFTER_SECONDS = 10;

    private static final Pattern STARTING = Pattern.compile("\"starting\"\\s*:\\s*(true|false)");

    private TrinoStartup() {
    }

    /** Does the engine's error say "I am starting"? By its Trino code, or by its message (a version that changes it). */
    static boolean isStartupError(SQLException e) {
        for (Throwable t = e; t != null; t = t.getCause() == t ? null : t.getCause()) {
            if (t instanceof SQLException sql && STARTUP_ERROR_CODES.contains(sql.getErrorCode())) {
                return true;
            }
            String message = t.getMessage();
            if (StringUtils.containsIgnoreCase(message, "server is still initializing")
                    || StringUtils.containsIgnoreCase(message, "No nodes available to run query")
                    || StringUtils.containsIgnoreCase(message, "SERVER_STARTING_UP")) {
                return true;
            }
        }
        return false;
    }

    /** {@code "starting"} from the body of {@code /v1/info}; empty if the body does not say. */
    static Optional<Boolean> startingOf(String body) {
        if (body == null) {
            return Optional.empty();
        }
        Matcher m = STARTING.matcher(body);
        return m.find() ? Optional.of(Boolean.parseBoolean(m.group(1))) : Optional.empty();
    }

    /**
     * {@code GET https://<host>:<port>/v1/info} with FULL verification against the certificate {@code pem} only
     * (host name included). Empty if the coordinator does not answer, answers something other than 200, or does not
     * say {@code starting}: the caller then keeps what it knew. BLOCKING: to be called off the event loop.
     */
    static Optional<Boolean> probe(String host, int port, String pem, Duration timeout) {
        if (StringUtils.isAnyBlank(host, pem)) {
            return Optional.empty();
        }
        try {
            SSLParameters parameters = new SSLParameters();
            parameters.setEndpointIdentificationAlgorithm("HTTPS");
            HttpClient client = HttpClient.newBuilder()
                    .sslContext(pinned(pem))
                    .sslParameters(parameters)
                    .connectTimeout(timeout)
                    .followRedirects(HttpClient.Redirect.NEVER)
                    .proxy(HttpClient.Builder.NO_PROXY)
                    .build();
            HttpRequest request = HttpRequest.newBuilder(URI.create("https://" + host + ":" + port + "/v1/info"))
                    .timeout(timeout)
                    .header("Accept", "application/json")
                    .GET()
                    .build();
            HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            return response.statusCode() == 200 ? startingOf(response.body()) : Optional.empty();
        } catch (IOException | GeneralSecurityException | IllegalArgumentException e) {
            return Optional.empty();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Optional.empty();
        }
    }

    /** A TLS context that trusts only the certificates of {@code pem}. */
    static SSLContext pinned(String pem) throws GeneralSecurityException, IOException {
        KeyStore store = KeyStore.getInstance(KeyStore.getDefaultType());
        store.load(null, null);
        int i = 0;
        for (Certificate certificate : CertificateFactory.getInstance("X.509")
                .generateCertificates(new ByteArrayInputStream(pem.getBytes(StandardCharsets.US_ASCII)))) {
            store.setCertificateEntry("pin-" + i++, certificate);
        }
        if (i == 0) {
            throw new GeneralSecurityException("no certificate in the pinned PEM");
        }
        TrustManagerFactory trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trust.init(store);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, trust.getTrustManagers(), null);
        return context;
    }
}
