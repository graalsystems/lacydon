package graal.systems.system.scheduler.k8s;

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
import java.time.Duration;
import java.util.Map;

/**
 * The HTTPS client through which graal-api ADMINISTERS and INSPECTS a managed data store (ADR 0120 §2): FULL
 * verification (chain AND host name) against the data store's self-signed certificate ONLY, no proxy, no
 * redirect, bounded response. The same rule as {@code TrinoStartup} (JDK HTTP client, no new dependency).
 * BLOCKING: to be called through {@code Blocking.call}.
 */
public final class DataStoreHttp {

    /** Beyond this, the response is truncated: an inspection has no need to read a megabyte. */
    static final int MAX_BODY = 1024 * 1024;

    private DataStoreHttp() {
    }

    public record Response(int status, String body) {
    }

    /** {@code GET} of {@code url}, headers {@code headers} (never logged). */
    public static Response get(String url, Map<String, String> headers, String pem, Duration timeout) throws IOException {
        return send("GET", url, headers, null, pem, timeout);
    }

    /**
     * {@code GET} over PLAIN HTTP of {@code url} ({@code http://} only, never {@code https://}): for an engine that
     * cannot serve TLS (Ecphoria, REST on 8432 in clear) and whose address is only reachable inside the cluster,
     * behind the data store's NetworkPolicy. Neither proxy nor redirect, bounded response. Nothing is pinned: use
     * only for such an engine.
     */
    public static Response getPlain(String url, Map<String, String> headers, Duration timeout) throws IOException {
        if (StringUtils.isBlank(url) || !url.startsWith("http://")) {
            throw new IOException("a plain-HTTP data store is reached in http://");
        }
        try {
            HttpClient client = HttpClient.newBuilder()
                    .connectTimeout(timeout)
                    .followRedirects(HttpClient.Redirect.NEVER)
                    .proxy(HttpClient.Builder.NO_PROXY)
                    .build();
            HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(url)).timeout(timeout).header("Accept", "application/json").GET();
            headers.forEach(request::header);
            HttpResponse<byte[]> response = client.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
            byte[] body = response.body() == null ? new byte[0] : response.body();
            return new Response(response.statusCode(), new String(body, 0, Math.min(body.length, MAX_BODY), StandardCharsets.UTF_8));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted", e);
        }
    }

    /** The {@code Authorization: Basic} header of an account (OpenSearch, Neo4j); never logged. */
    public static Map<String, String> basic(String user, String password) {
        return Map.of("Authorization", "Basic " + java.util.Base64.getEncoder()
                .encodeToString((user + ":" + password).getBytes(StandardCharsets.UTF_8)));
    }

    /**
     * {@code method} of {@code url} with a JSON body ({@code null}: none) — the ADMINISTRATION actions of a data
     * store (draining during a scale-down, lot 9). Same rules as {@link #get}: pinned TLS, neither proxy nor
     * redirect, bounded response.
     */
    public static Response send(String method, String url, Map<String, String> headers, String json, String pem, Duration timeout) throws IOException {
        if (StringUtils.isAnyBlank(url, pem) || !url.startsWith("https://")) {
            throw new IOException("a data store is reached in https, pinned on its certificate");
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
            HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(url)).timeout(timeout).header("Accept", "application/json")
                    .method(method, json == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8));
            if (json != null) {
                request.header("Content-Type", "application/json");
            }
            headers.forEach(request::header);
            HttpResponse<byte[]> response = client.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
            byte[] body = response.body() == null ? new byte[0] : response.body();
            int length = Math.min(body.length, MAX_BODY);
            return new Response(response.statusCode(), new String(body, 0, length, StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IOException("the certificate of the data store can not be pinned", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted", e);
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
