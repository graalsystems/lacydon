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
import com.azure.core.credential.TokenRequestContext;
import com.azure.core.http.HttpClient;
import com.sun.net.httpserver.HttpServer;
import graal.systems.core.InternalException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The token of a service principal (Azure bucket, 2026-10-27) against a mocked Entra ID: the
 * "client credentials" flow as Microsoft describes it, the token kept until five minutes before its
 * expiration, and a refusal that names only the OAuth code — never the secret.
 */
class AzureClientSecretCredentialTest {

    private static final String TENANT = "3b72b1c7-aea9-48a5-a5c3-4079d37a2456";
    private static final TokenRequestContext STORAGE = new TokenRequestContext().addScopes("https://storage.azure.com/.default");

    private HttpServer server;
    private final List<String> paths = Collections.synchronizedList(new ArrayList<>());
    private final List<Map<String, String>> forms = Collections.synchronizedList(new ArrayList<>());
    private final AtomicReference<String> answer = new AtomicReference<>();
    private final AtomicReference<Integer> status = new AtomicReference<>(200);

    @BeforeEach
    void start() throws IOException {
        this.server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        this.server.createContext("/", exchange -> {
            this.paths.add(exchange.getRequestMethod() + " " + exchange.getRequestURI().getPath() + " " + exchange.getRequestHeaders().getFirst("Content-Type"));
            this.forms.add(form(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
            byte[] body = this.answer.get().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(this.status.get(), body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        this.server.start();
    }

    @AfterEach
    void stop() {
        this.server.stop(0);
    }

    private String authority() {
        return "http://127.0.0.1:" + this.server.getAddress().getPort() + "/";
    }

    @Test
    @DisplayName("POST <authority>/<tenant>/oauth2/v2.0/token, client_credentials grant, storage scope; token kept")
    void clientCredentialsFlowAndCache() {
        this.answer.set("{\"token_type\":\"Bearer\",\"expires_in\":3599,\"access_token\":\"token-1\"}");
        MutableClock clock = new MutableClock(Instant.parse("2026-10-27T10:00:00Z"));
        AzureClientSecretCredential credential = new AzureClientSecretCredential(HttpClient.createDefault(), authority(), TENANT, "client-id", "secret+with&signs=", clock);

        AccessToken first = credential.getToken(STORAGE).block();
        assertThat(first.getToken()).isEqualTo("token-1");
        assertThat(first.getExpiresAt().toInstant()).isEqualTo(Instant.parse("2026-10-27T10:59:59Z"));
        assertThat(this.paths).containsExactly("POST /" + TENANT + "/oauth2/v2.0/token application/x-www-form-urlencoded");
        assertThat(this.forms.getFirst()).containsExactlyInAnyOrderEntriesOf(Map.of(
                "grant_type", "client_credentials",
                "client_id", "client-id",
                "client_secret", "secret+with&signs=",
                "scope", "https://storage.azure.com/.default"));

        // Kept: no further request as long as more than five minutes remain.
        clock.advance(Duration.ofMinutes(50));
        assertThat(credential.getToken(STORAGE).block().getToken()).isEqualTo("token-1");
        assertThat(this.paths).hasSize(1);

        // Less than five minutes from expiration: renewed.
        this.answer.set("{\"token_type\":\"Bearer\",\"expires_in\":\"3599\",\"access_token\":\"token-2\"}");
        clock.advance(Duration.ofMinutes(6));
        assertThat(credential.getToken(STORAGE).block().getToken()).isEqualTo("token-2");
        assertThat(this.paths).hasSize(2);
    }

    @Test
    @DisplayName("an Entra ID refusal: 400 BUCKET_STORAGE_REFUSED naming invalid_client, without the secret or the description")
    void refusalNamesTheOauthCodeOnly() {
        this.status.set(401);
        this.answer.set("{\"error\":\"invalid_client\",\"error_description\":\"AADSTS7000215: Invalid client secret provided. Trace ID: x\"}");
        AzureClientSecretCredential credential = new AzureClientSecretCredential(HttpClient.createDefault(), authority(), TENANT, "client-id", "the-client-secret", Clock.systemUTC());

        assertThatThrownBy(() -> credential.getToken(STORAGE).block())
                .isInstanceOf(InternalException.class)
                .satisfies(e -> {
                    InternalException internal = (InternalException) e;
                    assertThat(internal.getError().getCode()).isEqualTo("BUCKET_STORAGE_REFUSED");
                    assertThat(internal.getError().getMessage()).contains("invalid_client").contains("401")
                            .doesNotContain("the-client-secret").doesNotContain("AADSTS");
                });
    }

    @Test
    @DisplayName("a tenant that is neither a GUID nor a domain does not enter the token URL")
    void tenantIsNotAnUrlFragment() {
        for (String tenant : new String[]{"../common", "a/b", "x?y=1", "", null}) {
            assertThatThrownBy(() -> new AzureClientSecretCredential(HttpClient.createDefault(), authority(), tenant, "c", "s", Clock.systemUTC()))
                    .as(String.valueOf(tenant))
                    .isInstanceOf(InternalException.class)
                    .hasMessageContaining("BUCKET_INVALID");
        }
        assertThat(this.paths).isEmpty();
    }

    private static Map<String, String> form(String body) {
        Map<String, String> values = new LinkedHashMap<>();
        for (String pair : body.split("&")) {
            int equals = pair.indexOf('=');
            if (equals > 0) {
                values.put(URLDecoder.decode(pair.substring(0, equals), StandardCharsets.UTF_8), URLDecoder.decode(pair.substring(equals + 1), StandardCharsets.UTF_8));
            }
        }
        return values;
    }

    private static final class MutableClock extends Clock {
        private Instant now;

        MutableClock(Instant now) {
            this.now = now;
        }

        void advance(Duration duration) {
            this.now = this.now.plus(duration);
        }

        @Override
        public java.time.ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return this.now;
        }
    }
}
