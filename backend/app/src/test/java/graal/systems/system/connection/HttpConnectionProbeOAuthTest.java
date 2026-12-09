package graal.systems.system.connection;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.app.testing.FakeOAuthServer;
import graal.systems.core.InternalException;
import graal.systems.system.ConnectionTestResult;
import graal.systems.system.DataConnection;
import graal.systems.system.scheduler.k8s.SelfSignedCertificate;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.http.HttpClient;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * La sonde DIRECTE d'une connexion {@code http} en mode OAuth (ADR 0112 ; k3d, sur site : graal-api fait l'échange pour
 * le test et l'inspection, jamais pour un run) : un VRAI échange contre {@link FakeOAuthServer} (HTTPS local), pour les
 * deux modes — l'assertion RS256 signée par graal-api est vérifiée par le serveur avec la clé publique — puis le GET
 * de l'API avec le jeton obtenu. Un refus est nommé par son statut, jamais par le corps.
 */
class HttpConnectionProbeOAuthTest {

    private static final String SCOPE = "https://graph.microsoft.com/.default";
    private static final String CLIENT_SECRET = String.join("-", "secret", "client", "de", "test", "jamais", "journalise");

    private FakeOAuthServer server;
    private HttpConnectionProbe probe;

    @BeforeEach
    void start() throws Exception {
        // La boucle locale n'est jamais permise à la sonde directe, même par allowed-cidrs : une adresse du poste.
        String host = TestAddresses.reachableIpv4();
        org.junit.jupiter.api.Assumptions.assumeTrue(host != null, "aucune adresse IPv4 hors boucle locale sur ce poste");
        this.server = new FakeOAuthServer(host);
        this.probe = new HttpConnectionProbe(HttpClient.newBuilder().sslContext(this.server.clientContext())
                .connectTimeout(Duration.ofSeconds(5)).followRedirects(HttpClient.Redirect.NEVER).build());
        this.probe.setAllowedCidrs(host + "/32");
    }

    @AfterEach
    void stop() {
        if (this.server != null) {
            this.server.close();
        }
    }

    private DataConnection connection(String auth) {
        DataConnection c = new DataConnection();
        c.setId("c-" + auth);
        c.setType(DataConnection.HTTP);
        c.setBaseUrl(this.server.baseUrl());
        c.setPath(FakeOAuthServer.API_PATH);
        c.setAuthType(auth);
        c.setTokenUrl(this.server.tokenUrl());
        return c;
    }

    @Test
    @DisplayName("client_credentials : jeton obtenu (client, secret, portée), puis GET de l'API avec Bearer → HTTP 200")
    void clientCredentials() {
        this.server.expectClientCredentials("client-graph", CLIENT_SECRET, SCOPE);
        DataConnection c = connection(DataConnection.OAUTH2_CLIENT_CREDENTIALS);
        c.setClientId("client-graph");
        c.setScope(SCOPE);

        ConnectionTestResult r = this.probe.test(c, CLIENT_SECRET);
        assertThat(r.isOk()).as(r.getMessage()).isTrue();
        assertThat(r.getMessage()).isEqualTo("HTTP 200");
        assertThat(this.server.tokenRequests()).singleElement().satisfies(form -> assertThat(form)
                .containsEntry("grant_type", "client_credentials").containsEntry("client_secret", CLIENT_SECRET));
        // L'inspection passe par le même jeton.
        assertThat(this.probe.inspect(c, CLIENT_SECRET, null, 10).getRows()).hasSize(1);
    }

    @Test
    @DisplayName("jwt-bearer : graal-api signe l'assertion RS256, le serveur la VÉRIFIE avec la clé publique, puis GET → 200")
    void jwtBearer() throws Exception {
        SelfSignedCertificate key = SelfSignedCertificate.generate(List.of("compte-de-service.test"), Instant.now());
        String issuer = "graal-ga@projet-c360.iam.gserviceaccount.com";
        this.server.expectJwtBearer(key.certificatePem(), issuer, "https://www.googleapis.com/auth/analytics.readonly", null);
        DataConnection c = connection(DataConnection.OAUTH2_JWT_BEARER);
        c.setScope("https://www.googleapis.com/auth/analytics.readonly");
        String jsonKey = FakeOAuthServer.serviceAccountJson(key.privateKeyPem(), issuer, "kid-1");

        ConnectionTestResult r = this.probe.test(c, jsonKey);
        assertThat(r.isOk()).as(r.getMessage()).isTrue();
        assertThat(this.server.verifiedAssertions()).hasSize(1);
        Map<String, String> form = this.server.tokenRequests().getFirst();
        assertThat(form).containsEntry("grant_type", "urn:ietf:params:oauth:grant-type:jwt-bearer").doesNotContainKey("client_secret");
        assertThat(form.get("assertion")).doesNotContain("PRIVATE");
    }

    @Test
    @DisplayName("refus du point de jeton : message fixe avec le statut, ni secret ni corps ; l'API n'est pas appelée")
    void refusedCredentials() {
        this.server.expectClientCredentials("client-graph", "un-autre-secret", SCOPE);
        DataConnection c = connection(DataConnection.OAUTH2_CLIENT_CREDENTIALS);
        c.setClientId("client-graph");
        c.setScope(SCOPE);
        ConnectionTestResult r = this.probe.test(c, CLIENT_SECRET);
        assertThat(r.isOk()).isFalse();
        assertThat(r.getMessage()).isEqualTo("token endpoint refused the credentials: HTTP 401")
                .doesNotContain(FakeOAuthServer.REFUSAL_DETAIL).doesNotContain(CLIENT_SECRET);
        assertThatThrownBy(() -> this.probe.inspect(c, CLIENT_SECRET, null, 10)).isInstanceOf(InternalException.class)
                .hasMessageContaining("HTTP 401");
    }

    @Test
    @DisplayName("l'hôte de token_url passe la politique de destination : hors allowed-cidrs → refus avant tout envoi")
    void tokenHostIsChecked() {
        this.probe.setAllowedCidrs("");
        DataConnection c = connection(DataConnection.OAUTH2_CLIENT_CREDENTIALS);
        c.setClientId("client-graph");
        assertThatThrownBy(() -> this.probe.checkDestination(c)).isInstanceOf(InternalException.class);
        assertThat(this.server.tokenRequests()).isEmpty();
    }
}
