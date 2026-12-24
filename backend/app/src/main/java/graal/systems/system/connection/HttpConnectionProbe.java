package graal.systems.system.connection;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.net.DestinationPolicy;
import graal.systems.system.ConnectionInspection;
import graal.systems.system.ConnectionTestResult;
import graal.systems.system.DataConnection;
import graal.systems.system.OAuthTokens;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.adapter.ConnectionProbeAdapter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;

/**
 * REST API (F1.4, lot L07): a {@code GET} on {@code base_url + path}, authenticated by the linked
 * secret ({@code bearer}, {@code basic} or token in a named header). No redirect followed (a
 * redirect to another host would carry the token away); the host goes through the destination policy.
 *
 * <p>OAuth modes (ADR 0112, DIRECT call only — test and inspection, never a run): the token is first
 * obtained from {@code token_url}, whose host goes through the same destination policy; client secret, or
 * assertion signed here ({@link OAuthTokens}). A refusal is named by its status, never by the body.</p>
 *
 * <p>The preview looks for the records: the root if it is an array, otherwise the first array
 * of objects among {@code data}, {@code items}, {@code results}, {@code records}, then the first
 * array found at the first level.</p>
 */
@Slf4j
@Component
public class HttpConnectionProbe implements ConnectionProbeAdapter {

    static final long MAX_BODY_BYTES = 8L * 1024 * 1024;
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private DestinationPolicy destinations = DestinationPolicy.STRICT;
    /** The clock of the JWT assertion; replaceable by tests. */
    private java.time.Clock clock = java.time.Clock.systemUTC();

    void setClock(java.time.Clock clock) {
        this.clock = clock;
    }

    /** The token endpoint refused or did not return a bearer token: FIXED message, never the body. */
    static final class TokenRefusedException extends Exception {
        TokenRefusedException(String message) {
            super(message);
        }
    }
    private final HttpClient client;

    public HttpConnectionProbe() {
        this(HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build());
    }

    /** Tests: a client that trusts the certificate of a fake local server (still without redirects). */
    HttpConnectionProbe(HttpClient client) {
        this.client = client;
    }

    @Value("${graal.connections.allowed-cidrs:}")
    void setAllowedCidrs(String cidrs) {
        this.destinations = DestinationPolicy.of(cidrs);
    }

    @Override
    public boolean supports(String type) {
        return DataConnection.HTTP.equals(type);
    }

    /** The anti-SSRF guard of {@link #get}, alone (test by a run, ADR 0071 addendum of 2026-11-04). */
    @Override
    public void checkDestination(DataConnection c) {
        URI base;
        try {
            base = URI.create(c.getBaseUrl() == null ? "" : c.getBaseUrl());
        } catch (IllegalArgumentException e) {
            throw StandardErrorCodes.CONNECTION_INVALID.wrapAsException("base_url is not a URL");
        }
        Probes.checkHost(this.destinations, base.getHost());
        if (c.oauth()) {
            Probes.checkHost(this.destinations, tokenUri(c).getHost());
        }
    }

    private static URI tokenUri(DataConnection c) {
        try {
            return URI.create(c.getTokenUrl() == null ? "" : c.getTokenUrl());
        } catch (IllegalArgumentException e) {
            throw StandardErrorCodes.CONNECTION_INVALID.wrapAsException("token_url is not a URL");
        }
    }

    /** The bearer token of an OAuth mode, obtained by ONE request to the token endpoint (without redirects). */
    String bearerToken(DataConnection c, String secret) throws IOException, InterruptedException, TokenRefusedException {
        URI token = tokenUri(c);
        if (!"https".equalsIgnoreCase(token.getScheme())) {
            throw StandardErrorCodes.CONNECTION_INVALID.wrapAsException("token_url must be https");
        }
        Probes.checkHost(this.destinations, token.getHost());
        String credential;
        try {
            credential = OAuthTokens.credential(c, secret, this.clock.instant());
        } catch (OAuthTokens.InvalidCredentialException e) {
            throw StandardErrorCodes.CONNECTION_SECRET.wrapAsException("secret " + c.getSecretId() + ": " + e.getMessage());
        }
        HttpRequest request = HttpRequest.newBuilder(token)
                .timeout(Duration.ofSeconds(30))
                .header("Accept", "application/json")
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(OAuthTokens.form(c, credential), StandardCharsets.UTF_8))
                .build();
        HttpResponse<InputStream> response = this.client.send(request, HttpResponse.BodyHandlers.ofInputStream());
        byte[] body;
        try (InputStream in = response.body()) {
            body = FilePreviews.readAtMost(in, OAuthTokens.MAX_RESPONSE_BYTES);
        }
        int status = response.statusCode();
        if (status < 200 || status >= 300) {
            log.info("Connection {} (http, {}): the token endpoint answered HTTP {}{}", c.getId(), c.getAuthType(), status,
                    OAuthTokens.error(body).map(e -> " (" + e + ")").orElse(""));
            throw new TokenRefusedException(graal.systems.system.ConnectionTestRuns.tokenRefused(status));
        }
        return OAuthTokens.accessToken(body)
                .orElseThrow(() -> new TokenRefusedException(graal.systems.system.ConnectionTestRuns.tokenRefused(status)));
    }

    private HttpResponse<InputStream> get(DataConnection c, String secret, String path) throws IOException, InterruptedException, TokenRefusedException {
        URI base = URI.create(c.getBaseUrl());
        Probes.checkHost(this.destinations, base.getHost());
        String bearer = c.oauth() ? bearerToken(c, secret) : null;
        String target = path == null || path.isBlank() ? (c.getPath() == null ? "/" : c.getPath()) : path.startsWith("/") ? path : "/" + path;
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(c.getBaseUrl() + target))
                .timeout(Duration.ofSeconds(30))
                .header("Accept", "application/json")
                .GET();
        switch (c.getAuthType() == null ? "none" : c.getAuthType()) {
            case DataConnection.OAUTH2_CLIENT_CREDENTIALS, DataConnection.OAUTH2_JWT_BEARER -> request.header("Authorization", "Bearer " + bearer);
            case "bearer" -> request.header("Authorization", "Bearer " + secret);
            case "basic" -> request.header("Authorization", "Basic " + Base64.getEncoder().encodeToString(
                    (c.getUsername() + ":" + secret).getBytes(StandardCharsets.UTF_8)));
            case "header" -> request.header(c.getAuthHeader(), secret);
            default -> {
            }
        }
        return this.client.send(request.build(), HttpResponse.BodyHandlers.ofInputStream());
    }

    @Override
    public ConnectionTestResult test(DataConnection c, String secret) {
        long start = System.nanoTime();
        try {
            HttpResponse<InputStream> response = get(c, secret, null);
            try (InputStream ignored = response.body()) {
                int status = response.statusCode();
                boolean ok = status >= 200 && status < 300;
                return Probes.result(ok, start, ok ? "HTTP " + status : status == 401 || status == 403
                        ? "HTTP " + status + ": authentication refused" : "HTTP " + status, response.headers().firstValue("server").orElse(null));
            }
        } catch (graal.systems.core.InternalException e) {
            throw e;
        } catch (TokenRefusedException e) {
            return Probes.result(false, start, e.getMessage(), null);
        } catch (IOException e) {
            log.warn("Connection {} (http) unreachable: {}", c.getId(), e.getClass().getSimpleName());
            return Probes.result(false, start, "API unreachable", null);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Probes.result(false, start, "interrupted", null);
        }
    }

    @Override
    public ConnectionInspection inspect(DataConnection c, String secret, String object, int limit) {
        long start = System.nanoTime();
        try {
            HttpResponse<InputStream> response = get(c, secret, object);
            byte[] body;
            try (InputStream in = response.body()) {
                body = FilePreviews.readAtMost(in, MAX_BODY_BYTES);
            }
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw StandardErrorCodes.CONNECTION_INVALID.wrapAsException("HTTP " + response.statusCode());
            }
            JsonNode root;
            try {
                root = JSON.readTree(body);
            } catch (RuntimeException e) {
                throw StandardErrorCodes.CONNECTION_INVALID.wrapAsException("the response is not JSON");
            }
            JsonNode records = records(root);
            if (records == null) {
                throw StandardErrorCodes.CONNECTION_INVALID.wrapAsException("no array of records found in the JSON response");
            }
            ConnectionInspection inspection = FilePreviews.json(records.toString().getBytes(StandardCharsets.UTF_8), limit);
            inspection.setFormat("json");
            inspection.setObject(object);
            inspection.setElapsedMs((System.nanoTime() - start) / 1_000_000);
            return inspection;
        } catch (graal.systems.core.InternalException e) {
            throw e;
        } catch (TokenRefusedException e) {
            throw StandardErrorCodes.CONNECTION_INVALID.wrapAsException(e.getMessage());
        } catch (IOException e) {
            log.warn("Connection {} (http) unreachable: {}", c.getId(), e.getClass().getSimpleName());
            throw StandardErrorCodes.CONNECTION_INVALID.wrapAsException("API unreachable");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw StandardErrorCodes.CONNECTION_INVALID.wrapAsException("interrupted");
        }
    }

    static JsonNode records(JsonNode root) {
        if (root == null) {
            return null;
        }
        if (root.isArray()) {
            return root;
        }
        if (!root.isObject()) {
            return null;
        }
        for (String key : new String[]{"data", "items", "results", "records"}) {
            JsonNode n = root.get(key);
            if (n != null && n.isArray()) {
                return n;
            }
        }
        for (Map.Entry<String, JsonNode> e : root.properties()) {
            if (e.getValue().isArray()) {
                return e.getValue();
            }
        }
        return null;
    }
}
