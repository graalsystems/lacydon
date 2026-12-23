package graal.systems.system.blob.azure;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.azure.core.credential.AccessToken;
import com.azure.core.credential.TokenCredential;
import com.azure.core.credential.TokenRequestContext;
import com.azure.core.http.HttpClient;
import com.azure.core.http.HttpHeaderName;
import com.azure.core.http.HttpMethod;
import com.azure.core.http.HttpRequest;
import graal.systems.system.StandardErrorCodes;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.regex.Pattern;

/**
 * The Entra ID token of a service principal, through the OAuth 2.0 "client credentials" flow
 * ({@code POST <authority>/<tenant>/oauth2/v2.0/token}) — what {@code ClientSecretCredential}
 * of azure-identity does, without MSAL or its dependencies: the storage SDK only needs a
 * {@link TokenCredential}. Goes through the azure-core HTTP client the SDK already uses.
 *
 * <p>The token is kept until five minutes from its expiry. A refusal from Entra ID becomes a 400
 * {@code BUCKET_STORAGE_REFUSED} that only names the OAuth code ({@code invalid_client}…): neither the
 * secret nor the Entra ID description gets out.</p>
 */
final class AzureClientSecretCredential implements TokenCredential {

    private static final Pattern OAUTH_ERROR = Pattern.compile("^[a-z_]{1,64}$");
    private static final Duration REFRESH_MARGIN = Duration.ofMinutes(5);
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final HttpClient http;
    private final String tokenUrl;
    private final String clientId;
    private final String clientSecret;
    private final Clock clock;
    private volatile AccessToken cached;

    AzureClientSecretCredential(HttpClient http, String authorityHost, String tenantId, String clientId, String clientSecret, Clock clock) {
        if (!graal.systems.system.AzureUri.isTenantId(tenantId)) {
            throw StandardErrorCodes.BUCKET_INVALID.wrapAsException("uri.tenant_id must be a tenant GUID or domain name");
        }
        String authority = authorityHost.endsWith("/") ? authorityHost.substring(0, authorityHost.length() - 1) : authorityHost;
        this.http = http;
        this.tokenUrl = authority + "/" + tenantId + "/oauth2/v2.0/token";
        this.clientId = clientId;
        this.clientSecret = clientSecret;
        this.clock = clock;
    }

    @Override
    public Mono<AccessToken> getToken(TokenRequestContext request) {
        return Mono.defer(() -> {
            AccessToken token = this.cached;
            if (token != null && token.getExpiresAt().isAfter(OffsetDateTime.now(this.clock).plus(REFRESH_MARGIN))) {
                return Mono.just(token);
            }
            return fetch(String.join(" ", request.getScopes())).doOnNext(fresh -> this.cached = fresh);
        });
    }

    private Mono<AccessToken> fetch(String scope) {
        String form = "grant_type=client_credentials"
                + "&client_id=" + encode(this.clientId)
                + "&client_secret=" + encode(this.clientSecret)
                + "&scope=" + encode(scope);
        HttpRequest request = new HttpRequest(HttpMethod.POST, this.tokenUrl)
                .setHeader(HttpHeaderName.CONTENT_TYPE, "application/x-www-form-urlencoded")
                .setHeader(HttpHeaderName.ACCEPT, "application/json")
                .setBody(form);
        return this.http.send(request)
                .flatMap(response -> response.getBodyAsString(StandardCharsets.UTF_8)
                        .defaultIfEmpty("")
                        .map(body -> toToken(response.getStatusCode(), body))
                        .doFinally(signal -> response.close()));
    }

    private AccessToken toToken(int status, String body) {
        JsonNode json;
        try {
            json = JSON.readTree(body.isEmpty() ? "{}" : body);
        } catch (RuntimeException e) {
            throw refused("HTTP " + status);
        }
        if (status != 200) {
            String error = json.path("error").asString("");
            throw refused(OAUTH_ERROR.matcher(error).matches() ? error + " (HTTP " + status + ")" : "HTTP " + status);
        }
        String accessToken = json.path("access_token").asString("");
        if (accessToken.isEmpty()) {
            throw refused("no access_token");
        }
        long expiresIn = json.path("expires_in").asLong(3600L);
        return new AccessToken(accessToken, OffsetDateTime.now(this.clock).plusSeconds(expiresIn));
    }

    private static RuntimeException refused(String reason) {
        return StandardErrorCodes.BUCKET_STORAGE_REFUSED.wrapAsException("Entra ID refused the service principal: " + reason);
    }

    private static String encode(String value) {
        return URLEncoder.encode(value == null ? "" : value, StandardCharsets.UTF_8);
    }
}
