package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.scheduler.k8s.SelfSignedCertificate;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.ByteArrayInputStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.KeyPairGenerator;
import java.security.PublicKey;
import java.security.Signature;
import java.security.cert.CertificateFactory;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link OAuthTokens} (ADR 0112) : l'assertion RS256 que graal-api signe pour un compte de service, VÉRIFIÉE par la clé
 * publique (en-tête, revendications, durée), à partir d'une clé JSON Google ou d'une clé PEM PKCS#8 ; les refus sans
 * valeur ; le corps de la requête de jeton ; la lecture d'une réponse.
 */
class OAuthTokensTest {

    static final JsonMapper JSON = JsonMapper.builder().build();
    static final String ISSUER = "graal-ga@projet-c360.iam.gserviceaccount.com";
    static final String TOKEN_URL = "https://oauth2.googleapis.com/token";
    static final Instant NOW = Instant.parse("2026-11-05T10:00:00Z");

    /** Une clé de compte de service jetable (RSA 2048, PKCS#8) et le certificat qui porte sa clé publique. */
    static final SelfSignedCertificate KEY = SelfSignedCertificate.generate(List.of("compte-de-service.test"), NOW);

    static String jsonKey(String pem, String email, String keyId) {
        return graal.systems.app.testing.FakeOAuthServer.serviceAccountJson(pem, email, keyId);
    }

    static PublicKey publicKey(SelfSignedCertificate certificate) throws Exception {
        return CertificateFactory.getInstance("X.509")
                .generateCertificate(new ByteArrayInputStream(certificate.certificatePem().getBytes(StandardCharsets.US_ASCII))).getPublicKey();
    }

    static DataConnection jwtConnection(String clientId, String subject) {
        DataConnection c = new DataConnection();
        c.setId("ga");
        c.setType(DataConnection.HTTP);
        c.setBaseUrl("https://analyticsdata.googleapis.com");
        c.setAuthType(DataConnection.OAUTH2_JWT_BEARER);
        c.setTokenUrl(TOKEN_URL);
        c.setClientId(clientId);
        c.setScope("https://www.googleapis.com/auth/analytics.readonly");
        c.setTokenSubject(subject);
        return c;
    }

    /** Vérifie la signature par la clé publique et rend {en-tête, revendications}. */
    static JsonNode[] verified(String assertion, PublicKey key) throws Exception {
        String[] parts = assertion.split("\\.");
        assertThat(parts).hasSize(3);
        Signature signature = Signature.getInstance("SHA256withRSA");
        signature.initVerify(key);
        signature.update((parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII));
        assertThat(signature.verify(Base64.getUrlDecoder().decode(parts[2]))).as("signature RS256").isTrue();
        return new JsonNode[]{JSON.readTree(Base64.getUrlDecoder().decode(parts[0])), JSON.readTree(Base64.getUrlDecoder().decode(parts[1]))};
    }

    @Test
    @DisplayName("clé JSON Google : assertion RS256 vérifiée par la clé publique, iss = client_email, kid, aud = token_url, exp = iat + 3600")
    void jsonKeyFileSignsAVerifiableAssertion() throws Exception {
        DataConnection c = jwtConnection(null, "analyste@c360.example");
        String assertion = OAuthTokens.credential(c, jsonKey(KEY.privateKeyPem(), ISSUER, "kid-1234"), NOW);

        JsonNode[] jwt = verified(assertion, publicKey(KEY));
        assertThat(jwt[0].get("alg").asString()).isEqualTo("RS256");
        assertThat(jwt[0].get("typ").asString()).isEqualTo("JWT");
        assertThat(jwt[0].get("kid").asString()).isEqualTo("kid-1234");
        assertThat(jwt[1].get("iss").asString()).isEqualTo(ISSUER);
        assertThat(jwt[1].get("aud").asString()).isEqualTo(TOKEN_URL);
        assertThat(jwt[1].get("scope").asString()).isEqualTo("https://www.googleapis.com/auth/analytics.readonly");
        assertThat(jwt[1].get("sub").asString()).isEqualTo("analyste@c360.example");
        assertThat(jwt[1].get("iat").asLong()).isEqualTo(NOW.getEpochSecond());
        assertThat(jwt[1].get("exp").asLong()).isEqualTo(NOW.getEpochSecond() + 3600);
        // La clé ne part pas dans l'assertion.
        assertThat(assertion).doesNotContain("PRIVATE").doesNotContain(KEY.privateKeyPem().substring(40, 80));
        // Une AUTRE clé ne vérifie pas la signature.
        SelfSignedCertificate other = SelfSignedCertificate.generate(List.of("autre.test"), NOW);
        Signature s = Signature.getInstance("SHA256withRSA");
        s.initVerify(publicKey(other));
        String[] parts = assertion.split("\\.");
        s.update((parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII));
        assertThat(s.verify(Base64.getUrlDecoder().decode(parts[2]))).isFalse();
    }

    @Test
    @DisplayName("clé PEM PKCS#8 seule : client_id est l'émetteur, exigé ; sans token_subject, pas de sub")
    void pemKeyNeedsTheIssuer() throws Exception {
        String assertion = OAuthTokens.credential(jwtConnection(ISSUER, null), KEY.privateKeyPem(), NOW);
        JsonNode[] jwt = verified(assertion, publicKey(KEY));
        assertThat(jwt[1].get("iss").asString()).isEqualTo(ISSUER);
        assertThat(jwt[1].has("sub")).isFalse();
        assertThat(jwt[0].has("kid")).isFalse();
        assertThatThrownBy(() -> OAuthTokens.credential(jwtConnection(null, null), KEY.privateKeyPem(), NOW))
                .isInstanceOf(OAuthTokens.InvalidCredentialException.class).hasMessageContaining("issuer");
    }

    @Test
    @DisplayName("refus nommés, sans la valeur : JSON sans clé, PEM illisible, RSA < 2048, client_id ≠ client_email, secret vide")
    void refusalsNeverCarryTheValue() throws Exception {
        String other = "autre@projet-c360.iam.gserviceaccount.com";
        assertThatThrownBy(() -> OAuthTokens.credential(jwtConnection(other, null), jsonKey(KEY.privateKeyPem(), ISSUER, "k"), NOW))
                .isInstanceOf(OAuthTokens.InvalidCredentialException.class).hasMessageContaining("client_email")
                .satisfies(e -> assertThat(e.getMessage()).doesNotContain(KEY.privateKeyPem().substring(40, 80)));
        // client_email hors de la forme de client_id (espace, saut de ligne) : refusé, comme un client_id.
        assertThatThrownBy(() -> OAuthTokens.credential(jwtConnection(null, null), jsonKey(KEY.privateKeyPem(), "a b@x\nInjected: 1", "k"), NOW))
                .hasMessageContaining("client_email").hasMessageContaining("printable ASCII");
        assertThatThrownBy(() -> OAuthTokens.credential(jwtConnection(null, null), "{\"client_email\":\"" + ISSUER + "\"}", NOW))
                .hasMessageContaining("no private_key");
        String garbage = "pas-une-cle-" + "x".repeat(40);
        assertThatThrownBy(() -> OAuthTokens.credential(jwtConnection(ISSUER, null), garbage, NOW))
                .hasMessageContaining("PKCS#8").satisfies(e -> assertThat(e.getMessage()).doesNotContain(garbage));
        KeyPairGenerator small = KeyPairGenerator.getInstance("RSA");
        small.initialize(1024);
        String label = "PRIVATE" + " KEY";
        String weak = "-----BEGIN " + label + "-----\n" + Base64.getMimeEncoder().encodeToString(small.generateKeyPair().getPrivate().getEncoded())
                + "\n-----END " + label + "-----\n";
        assertThatThrownBy(() -> OAuthTokens.credential(jwtConnection(ISSUER, null), weak, NOW)).hasMessageContaining("2048");
        assertThatThrownBy(() -> OAuthTokens.credential(jwtConnection(ISSUER, null), "", NOW)).hasMessageContaining("empty");
        assertThat(new OAuthTokens.SigningKey(null, ISSUER, "k").toString()).doesNotContain("key=");
    }

    @Test
    @DisplayName("client_credentials : le secret client tel quel, form client_secret_post encodé ; un secret sur deux lignes refusé")
    void clientCredentialsForm() {
        DataConnection c = new DataConnection();
        c.setId("graph");
        c.setType(DataConnection.HTTP);
        c.setAuthType(DataConnection.OAUTH2_CLIENT_CREDENTIALS);
        c.setTokenUrl("https://login.microsoftonline.com/tenant-x/oauth2/v2.0/token");
        c.setClientId("0b5f-client");
        c.setScope("https://graph.microsoft.com/.default");
        String secret = "s3cr&t=client+" + "z".repeat(8);
        assertThat(OAuthTokens.credential(c, secret, NOW)).isEqualTo(secret);
        Map<String, String> form = new LinkedHashMap<>();
        for (String pair : OAuthTokens.form(c, secret).split("&")) {
            int eq = pair.indexOf('=');
            form.put(pair.substring(0, eq), URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8));
        }
        assertThat(form).containsExactly(Map.entry("grant_type", "client_credentials"), Map.entry("client_id", "0b5f-client"),
                Map.entry("scope", "https://graph.microsoft.com/.default"), Map.entry("client_secret", secret));
        assertThatThrownBy(() -> OAuthTokens.credential(c, "a\nb", NOW)).hasMessageContaining("several lines");
        assertThat(OAuthTokens.grantType(c)).isEqualTo("client_credentials");
        assertThat(OAuthTokens.grantType(jwtConnection(ISSUER, null))).isEqualTo("urn:ietf:params:oauth:grant-type:jwt-bearer");
    }

    @Test
    @DisplayName("réponse : access_token porteur seulement ; error filtré, jamais error_description")
    void responses() {
        assertThat(OAuthTokens.accessToken("{\"token_type\":\"Bearer\",\"access_token\":\"abc.DEF-123_~+/=\"}".getBytes()))
                .contains("abc.DEF-123_~+/=");
        assertThat(OAuthTokens.accessToken("{\"access_token\":\"abc\"}".getBytes())).contains("abc");
        assertThat(OAuthTokens.accessToken("{\"token_type\":\"mac\",\"access_token\":\"abc\"}".getBytes())).isEmpty();
        assertThat(OAuthTokens.accessToken("{\"access_token\":\"a b\\nInjected: x\"}".getBytes())).isEmpty();
        assertThat(OAuthTokens.accessToken("pas du json".getBytes())).isEmpty();
        assertThat(OAuthTokens.error("{\"error\":\"invalid_client\",\"error_description\":\"AADSTS7000215\"}".getBytes())).contains("invalid_client");
        assertThat(OAuthTokens.error("{\"error\":\"Invalid Client <script>\"}".getBytes())).isEmpty();
    }
}
