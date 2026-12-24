package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.InternalException;
import graal.systems.system.DataConnection;
import graal.systems.system.LowCodeCredentials;
import graal.systems.system.Project;
import graal.systems.core.Secret;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The shape of the OAuth modes of an {@code http} connection (ADR 0112): fields required and normalized, erased
 * outside these modes, and the secret bound to the host of {@code token_url} — not that of {@code base_url}.
 */
class DataConnectionsOAuthTest {

    private static DataConnection http(String auth) {
        DataConnection c = new DataConnection();
        c.setName("graph");
        c.setType("http");
        c.setBaseUrl("https://graph.microsoft.com");
        c.setAuthType(auth);
        c.setSecretId("graph-client-secret");
        c.setTokenUrl("https://LOGIN.microsoftonline.com/0a1b2c3d-tenant/oauth2/v2.0/token");
        c.setClientId("6f1e-client-id");
        c.setScope("  https://graph.microsoft.com/.default  ");
        return c;
    }

    @Test
    @DisplayName("client_credentials (Entra): token_url over https, host in lowercase, scopes normalized, user cleared")
    void clientCredentials() {
        DataConnection c = http("oauth2-client-credentials");
        c.setUsername("ignored");
        DataConnections.validate(c);
        assertThat(c.getTokenUrl()).isEqualTo("https://login.microsoftonline.com/0a1b2c3d-tenant/oauth2/v2.0/token");
        assertThat(c.getScope()).isEqualTo("https://graph.microsoft.com/.default");
        assertThat(c.getUsername()).isNull();
        assertThat(c.getAuthHeader()).isNull();
        assertThat(c.oauth()).isTrue();
        assertThat(c.secretDestination()).isEqualTo("login.microsoftonline.com:443");
        assertThat(c.destination()).isEqualTo("graph.microsoft.com:443");

        DataConnection noClient = http("oauth2-client-credentials");
        noClient.setClientId(null);
        assertThatThrownBy(() -> DataConnections.validate(noClient)).hasMessageContaining("client_id is required");
        DataConnection noScope = http("oauth2-client-credentials");
        noScope.setScope(null);
        assertThat(DataConnections.validate(noScope).getScope()).isNull();
        DataConnection subject = http("oauth2-client-credentials");
        subject.setTokenSubject("someone@example.com");
        assertThatThrownBy(() -> DataConnections.validate(subject)).hasMessageContaining("token_subject is only for");
    }

    @Test
    @DisplayName("jwt-bearer (Google): scope required, client_id optional (JSON key), subject accepted")
    void jwtBearer() {
        DataConnection c = http("oauth2-jwt-bearer");
        c.setTokenUrl("https://oauth2.googleapis.com/token");
        c.setClientId(null);
        c.setScope("https://www.googleapis.com/auth/analytics.readonly https://www.googleapis.com/auth/drive.readonly");
        c.setTokenSubject("analyste@c360.example");
        DataConnections.validate(c);
        assertThat(c.getClientId()).isNull();
        assertThat(c.getTokenSubject()).isEqualTo("analyste@c360.example");
        assertThat(c.secretDestination()).isEqualTo("oauth2.googleapis.com:443");

        DataConnection noScope = http("oauth2-jwt-bearer");
        noScope.setScope(" ");
        assertThatThrownBy(() -> DataConnections.validate(noScope)).hasMessageContaining("scope is required");
    }

    @Test
    @DisplayName("token_url: https only, with no query, fragment, credential or '..'; required; secret required")
    void tokenUrlShape() {
        for (String bad : new String[]{"http://login.microsoftonline.com/t/token", "https://login.microsoftonline.com/t/token?x=1",
                "https://user:pw@login.microsoftonline.com/t", "https://login.microsoftonline.com/t#f", "https://login.microsoftonline.com/../t",
                "https://login.microsoftonline.com:70000/t", "ftp://x/y", ""}) {
            DataConnection c = http("oauth2-client-credentials");
            c.setTokenUrl(bad);
            assertThatThrownBy(() -> DataConnections.validate(c)).as(bad).isInstanceOf(InternalException.class).hasMessageContaining("token_url");
        }
        DataConnection noSecret = http("oauth2-client-credentials");
        noSecret.setSecretId(null);
        assertThatThrownBy(() -> DataConnections.validate(noSecret)).hasMessageContaining("login.microsoftonline.com:443");
        DataConnection badScope = http("oauth2-client-credentials");
        badScope.setScope("a\"b");
        assertThatThrownBy(() -> DataConnections.validate(badScope)).hasMessageContaining("scope");
        DataConnection badClient = http("oauth2-client-credentials");
        badClient.setClientId("a b");
        assertThatThrownBy(() -> DataConnections.validate(badClient)).hasMessageContaining("client_id");
    }

    @Test
    @DisplayName("outside the OAuth modes, the four fields are cleared (bearer, and a database)")
    void clearedOutsideOAuth() {
        DataConnection bearer = http("bearer");
        bearer.setTokenSubject("x@y");
        DataConnections.validate(bearer);
        assertThat(bearer.getTokenUrl()).isNull();
        assertThat(bearer.getClientId()).isNull();
        assertThat(bearer.getScope()).isNull();
        assertThat(bearer.getTokenSubject()).isNull();
        assertThat(bearer.secretDestination()).isEqualTo("graph.microsoft.com:443");

        DataConnection pg = new DataConnection();
        pg.setName("pg");
        pg.setType("postgresql");
        pg.setHost("pg.example.com");
        pg.setDatabase("analytics");
        pg.setUsername("dbt");
        pg.setSecretId("pg-secret");
        pg.setTokenUrl("https://x.example.com/token");
        pg.setClientId("c");
        DataConnections.validate(pg);
        assertThat(pg.getTokenUrl()).isNull();
        assertThat(pg.getClientId()).isNull();
    }

    @Test
    @DisplayName("the secret must be bound to the token_url host; bound to base_url (where the token goes), it is refused")
    void secretBoundToTheTokenHost() {
        DataConnection c = DataConnections.validate(http("oauth2-client-credentials"));
        Project project = new Project();
        project.setId("project");
        Secret both = secret("login.microsoftonline.com:443", "graph.microsoft.com:443");
        assertThat(DataConnectionManager.bound(project, c, both).block(Duration.ofSeconds(5))).isSameAs(both);
        assertThatThrownBy(() -> DataConnectionManager.bound(project, c, secret("graph.microsoft.com:443", "graph.microsoft.com:443")).block(Duration.ofSeconds(5)))
                .hasMessageContaining("is not bound to login.microsoftonline.com:443");
        // Review of 2026-11-05: the token goes to base_url; without the second label, or with another host, refusal.
        assertThatThrownBy(() -> DataConnectionManager.bound(project, c, secret("login.microsoftonline.com:443", null)).block(Duration.ofSeconds(5)))
                .hasMessageContaining("is not bound to the API graph.microsoft.com:443").hasMessageContaining("lowcode-api-host");
        DataConnection moved = DataConnections.validate(http("oauth2-client-credentials"));
        moved.setBaseUrl("https://evil.example");
        assertThatThrownBy(() -> DataConnectionManager.bound(project, moved, both).block(Duration.ofSeconds(5)))
                .hasMessageContaining("is not bound to the API evil.example:443");
    }

    @Test
    @DisplayName("OAuth mode: base_url over https required (the bearer token is sent there)")
    void oauthNeedsAnHttpsBaseUrl() {
        DataConnection c = http("oauth2-client-credentials");
        c.setBaseUrl("http://graph.microsoft.com");
        assertThatThrownBy(() -> DataConnections.validate(c)).hasMessageContaining("base_url must be https");
        DataConnection bearer = http("bearer");
        bearer.setBaseUrl("http://graph.microsoft.com");
        assertThat(DataConnections.validate(bearer).getBaseUrl()).isEqualTo("http://graph.microsoft.com");
    }

    private static Secret secret(String host, String apiHost) {
        Secret s = new Secret();
        s.setId("graph-client-secret");
        Map<String, String> labels = new java.util.HashMap<>(Map.of(LowCodeCredentials.PROJECT_LABEL, "project", LowCodeCredentials.SECRET_HOST_LABEL, host));
        if (apiHost != null) {
            labels.put(LowCodeCredentials.SECRET_API_HOST_LABEL, apiHost);
        }
        s.setLabels(labels);
        return s;
    }
}
