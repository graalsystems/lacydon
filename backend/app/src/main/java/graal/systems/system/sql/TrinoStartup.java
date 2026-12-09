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
 * Un moteur SQL dédié (Trino, Starburst — ADR 0100) qui DÉMARRE (2026-10-30).
 *
 * <p>Mesuré sur dev : la sonde de disponibilité du coordinateur ({@code httpGet /v1/info}) passe avant
 * {@code SERVER STARTED} — {@code /v1/info} répond 200 dès que le serveur HTTP écoute, avec {@code "starting":true}
 * dans le corps. Une sonde {@code httpGet} ne lit pas le corps, et l'image SEP n'a ni curl ni grep pour une sonde
 * {@code exec}. Pendant ~30 s, le pod est « Ready », l'entrepôt « running », et chaque requête échouait en 400
 * {@code DATAWAREHOUSE_QUERY_FAILED}. graal-api lit donc lui-même le corps de {@code /v1/info} (ressource PUBLIQUE de
 * Trino, aucun identifiant ne part) par le client TLS épinglé sur le certificat de l'entrepôt, comme le JDBC.</p>
 */
final class TrinoStartup {

    /** {@code StandardErrorCode} de Trino : {@code NO_NODES_AVAILABLE} (65541) et {@code SERVER_STARTING_UP} (65548). */
    static final Set<Integer> STARTUP_ERROR_CODES = Set.of(65541, 65548);

    /** Ce que le client conseille d'attendre avant de rejouer ({@code Retry-After}). */
    static final int RETRY_AFTER_SECONDS = 10;

    private static final Pattern STARTING = Pattern.compile("\"starting\"\\s*:\\s*(true|false)");

    private TrinoStartup() {
    }

    /** L'erreur du moteur dit-elle « je démarre » ? Par son code Trino, ou par son message (une version qui le change). */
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

    /** {@code "starting"} du corps de {@code /v1/info} ; vide si le corps ne le dit pas. */
    static Optional<Boolean> startingOf(String body) {
        if (body == null) {
            return Optional.empty();
        }
        Matcher m = STARTING.matcher(body);
        return m.find() ? Optional.of(Boolean.parseBoolean(m.group(1))) : Optional.empty();
    }

    /**
     * {@code GET https://<host>:<port>/v1/info} en vérification COMPLÈTE contre le seul certificat {@code pem} (nom
     * d'hôte compris). Vide si le coordinateur ne répond pas, répond autre chose que 200, ou ne dit pas
     * {@code starting} : l'appelant garde alors ce qu'il savait. BLOQUANT : à appeler hors de la boucle d'événements.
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
