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
 * Le client HTTPS par lequel graal-api ADMINISTRE et INSPECTE un magasin géré (ADR 0120 §2) : vérification COMPLÈTE
 * (chaîne ET nom d'hôte) contre le SEUL certificat auto-signé du magasin, aucun proxy, aucune redirection, réponse
 * bornée. La même règle que {@code TrinoStartup} (client HTTP du JDK, aucune dépendance nouvelle). BLOQUANT : à appeler
 * par {@code Blocking.call}.
 */
public final class DataStoreHttp {

    /** Au-delà, la réponse est tronquée : une inspection n'a pas à lire un mégaoctet. */
    static final int MAX_BODY = 1024 * 1024;

    private DataStoreHttp() {
    }

    public record Response(int status, String body) {
    }

    /** {@code GET} de {@code url}, en-têtes {@code headers} (jamais journalisés). */
    public static Response get(String url, Map<String, String> headers, String pem, Duration timeout) throws IOException {
        return send("GET", url, headers, null, pem, timeout);
    }

    /**
     * {@code GET} en HTTP CLAIR de {@code url} ({@code http://} seulement, jamais {@code https://}) : pour un moteur qui ne
     * sait pas servir TLS (Ecphoria, REST sur 8432 en clair) et dont l'adresse n'est joignable que dans le cluster, derrière
     * la NetworkPolicy du magasin. Ni proxy ni redirection, réponse bornée. Rien n'est épinglé : à n'utiliser que pour
     * un tel moteur.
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

    /** L'en-tête {@code Authorization: Basic} d'un compte (OpenSearch, Neo4j) ; jamais journalisé. */
    public static Map<String, String> basic(String user, String password) {
        return Map.of("Authorization", "Basic " + java.util.Base64.getEncoder()
                .encodeToString((user + ":" + password).getBytes(StandardCharsets.UTF_8)));
    }

    /**
     * {@code method} de {@code url} avec un corps JSON ({@code null} : aucun) — les gestes d'ADMINISTRATION d'un magasin
     * (drainage d'une descente d'échelle, lot 9). Mêmes règles que {@link #get} : TLS épinglé, ni proxy ni redirection,
     * réponse bornée.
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

    /** Un contexte TLS qui ne fait confiance qu'aux certificats de {@code pem}. */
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
