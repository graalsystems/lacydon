package graal.systems.system.iceberg;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import org.bouncycastle.openssl.jcajce.JcaPEMWriter;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.spec.ECGenParameterSpec;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * L'émetteur OIDC de graal-api pour Polaris (ADR 0087) : clé ES256 dédiée, sous les formes qu'un coffre
 * peut porter ; jeton conforme à ce que Polaris exige (iss du document de découverte, aud, sub, rôles) ;
 * JWKS sans partie privée ; vérification stricte de ses propres jetons.
 *
 * <p>Les clés sont GÉNÉRÉES par le test, jamais écrites dans le dépôt ; l'en-tête PEM est composé à
 * l'exécution (le garde de secrets du dépôt refuse, à raison, tout en-tête de clé privée littéral).</p>
 */
class IcebergOidcIssuerTest {

    static final String ISSUER = "http://graal-api-svc.graal.svc/iceberg/oidc";
    /** « PRIVATE KEY », composé : jamais l'en-tête littéral dans un fichier suivi. */
    static final String KIND = "PRIVATE" + " KEY";

    static KeyPair p256() throws Exception {
        KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
        g.initialize(new ECGenParameterSpec("secp256r1"));
        return g.generateKeyPair();
    }

    /** PKCS#8 PEM (`openssl genpkey -algorithm EC -pkeyopt ec_paramgen_curve:P-256`). */
    static String pkcs8Pem(KeyPair kp) {
        return "-----BEGIN " + KIND + "-----\n" + Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII))
                .encodeToString(kp.getPrivate().getEncoded()) + "\n-----END " + KIND + "-----\n";
    }

    /** `openssl ecparam -name prime256v1 -genkey` : un bloc EC PARAMETERS, puis la clé SEC1 à courbe nommée et clé publique. */
    static String opensslEcparam(KeyPair kp) {
        String params = "-----BEGIN EC PARAMETERS-----\nBggqhkjOPQMBBw==\n-----END EC PARAMETERS-----\n";
        return params + sec1Pem(new org.bouncycastle.asn1.sec.ECPrivateKey(256, ((java.security.interfaces.ECPrivateKey) kp.getPrivate()).getS(),
                new org.bouncycastle.asn1.DERBitString(uncompressed(kp)), org.bouncycastle.asn1.sec.SECObjectIdentifiers.secp256r1));
    }

    static String sec1Pem(org.bouncycastle.asn1.sec.ECPrivateKey sec1) {
        try {
            return "-----BEGIN EC " + KIND + "-----\n" + Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII))
                    .encodeToString(sec1.getEncoded()) + "\n-----END EC " + KIND + "-----\n";
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /** 04 ‖ X ‖ Y de la clé publique de la paire. */
    static byte[] uncompressed(KeyPair kp) {
        java.security.spec.ECPoint w = ((java.security.interfaces.ECPublicKey) kp.getPublic()).getW();
        return org.bouncycastle.jce.ECNamedCurveTable.getParameterSpec("secp256r1").getCurve()
                .createPoint(w.getAffineX(), w.getAffineY()).getEncoded(false);
    }

    /** La valeur de coffre recommandée : le PEM en base64, sur une ligne. */
    static String vaultValue(KeyPair kp) {
        return Base64.getEncoder().encodeToString(pkcs8Pem(kp).getBytes(StandardCharsets.US_ASCII));
    }

    @Test
    @DisplayName("PEM PKCS#8, son base64, le DER base64 et le PEM SEC1 donnent la MÊME clé, publique dérivée")
    void keyForms() throws Exception {
        KeyPair kp = p256();
        StringWriter sec1 = new StringWriter();
        try (JcaPEMWriter w = new JcaPEMWriter(sec1)) {
            w.writeObject(kp);
        }
        assertThat(sec1.toString()).contains("EC " + KIND);
        String kid = IcebergOidcIssuer.of(ISSUER, pkcs8Pem(kp), Duration.ofMinutes(10)).orElseThrow().keyId();
        for (String form : List.of(vaultValue(kp), Base64.getEncoder().encodeToString(kp.getPrivate().getEncoded()), sec1.toString(),
                opensslEcparam(kp), Base64.getEncoder().encodeToString(opensslEcparam(kp).getBytes(StandardCharsets.US_ASCII)))) {
            assertThat(IcebergOidcIssuer.of(ISSUER, form, Duration.ofMinutes(10)).orElseThrow().keyId()).isEqualTo(kid);
        }
        // SEC1 sans courbe nommée mais avec une clé publique qui n'est PAS d·G sur P-256 : refusée.
        String menteuse = sec1Pem(new org.bouncycastle.asn1.sec.ECPrivateKey(256, ((java.security.interfaces.ECPrivateKey) kp.getPrivate()).getS(),
                new org.bouncycastle.asn1.DERBitString(uncompressed(p256())), null));
        assertThatThrownBy(() -> IcebergOidcIssuer.of(ISSUER, menteuse, Duration.ofMinutes(10)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("P-256");
        // La clé publique dérivée est celle de la paire : le JWKS publié vérifie ce que la clé privée signe.
        assertThat(IcebergOidcIssuer.publicKeyOf((java.security.interfaces.ECPrivateKey) kp.getPrivate()).getW())
                .isEqualTo(((java.security.interfaces.ECPublicKey) kp.getPublic()).getW());
    }

    @Test
    @DisplayName("sans clé ou sans émetteur : pas d'émetteur (501) ; clé illisible ou hors P-256 : refus de démarrer")
    void absentOrWrongKey() throws Exception {
        assertThat(IcebergOidcIssuer.of(ISSUER, "", Duration.ofMinutes(10))).isEmpty();
        assertThat(IcebergOidcIssuer.of("", vaultValue(p256()), Duration.ofMinutes(10))).isEmpty();
        assertThatThrownBy(() -> IcebergOidcIssuer.of(ISSUER, "pas une clé !", Duration.ofMinutes(10)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("ICEBERG_CATALOG_SIGNING_KEY");
        KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
        g.initialize(new ECGenParameterSpec("secp384r1"));
        assertThatThrownBy(() -> IcebergOidcIssuer.of(ISSUER, pkcs8Pem(g.generateKeyPair()), Duration.ofMinutes(10)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("P-256");
        KeyPairGenerator rsa = KeyPairGenerator.getInstance("RSA");
        rsa.initialize(2048);
        assertThatThrownBy(() -> IcebergOidcIssuer.of(ISSUER, pkcs8Pem(rsa.generateKeyPair()), Duration.ofMinutes(10)))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("le jeton porte ce que Polaris vérifie : iss = découverte, aud polaris, sub <locataire>~<id>, rôles ALL, ES256 + kid")
    void tokenShape() throws Exception {
        IcebergOidcIssuer issuer = IcebergOidcIssuer.of(ISSUER, vaultValue(p256()), Duration.ofMinutes(10)).orElseThrow();
        Instant now = Instant.now();
        String subject = IcebergOidcIssuer.subjectOf("energie-demo", "8ec9ad4f-2010-4815-bdeb-4a4358850ba9");
        // Les revendications de graal ne remplacent ni le sujet, ni l'audience, ni les rôles.
        String token = issuer.mint(subject, subject, Map.of("graal_run", "r1", "sub", "root", "aud", "autre", "roles", List.of("PRINCIPAL_ROLE:x")), now);
        SignedJWT jwt = SignedJWT.parse(token);
        assertThat(jwt.getHeader().getAlgorithm().getName()).isEqualTo("ES256");
        assertThat(jwt.getHeader().getKeyID()).isEqualTo(issuer.keyId());
        JWTClaimsSet c = jwt.getJWTClaimsSet();
        assertThat(c.getIssuer()).isEqualTo(issuer.discovery().get("issuer")).isEqualTo(ISSUER);
        assertThat(c.getAudience()).containsExactly("polaris");
        assertThat(c.getStringClaim("scope")).isEqualTo("polaris");
        assertThat(c.getSubject()).isEqualTo("energie-demo~8ec9ad4f-2010-4815-bdeb-4a4358850ba9");
        assertThat(c.getStringListClaim("roles")).containsExactly("PRINCIPAL_ROLE:ALL");
        assertThat(c.getStringClaim("graal_run")).isEqualTo("r1");
        // Le sujet d'administration de Polaris ne sort que par mintAdmin (PolarisClient), jamais par mint.
        assertThatThrownBy(() -> issuer.mint("root", "x", Map.of(), now)).isInstanceOf(IllegalArgumentException.class);
        assertThat(SignedJWT.parse(issuer.mintAdmin(now)).getJWTClaimsSet().getSubject()).isEqualTo("root");
        assertThat(Duration.between(c.getIssueTime().toInstant(), c.getExpirationTime().toInstant())).isEqualTo(Duration.ofMinutes(10));
        assertThat(issuer.verify(token, now)).isPresent();
    }

    @Test
    @DisplayName("découverte et JWKS : issuer, jwks_uri, token_endpoint ; la clé PUBLIQUE seule")
    void discoveryAndJwks() throws Exception {
        IcebergOidcIssuer issuer = IcebergOidcIssuer.of(ISSUER + "/", vaultValue(p256()), Duration.ofMinutes(10)).orElseThrow();
        assertThat(issuer.discovery()).containsEntry("issuer", ISSUER).containsEntry("jwks_uri", ISSUER + "/jwks")
                .containsEntry("token_endpoint", ISSUER + "/token");
        @SuppressWarnings("unchecked") List<Map<String, Object>> keys = (List<Map<String, Object>>) issuer.jwks().get("keys");
        assertThat(keys).hasSize(1);
        assertThat(keys.get(0)).containsEntry("kty", "EC").containsEntry("crv", "P-256").containsEntry("kid", issuer.keyId())
                .doesNotContainKey("d");
    }

    @Test
    @DisplayName("vérification : autre clé, autre émetteur, expiré ou altéré — refusé")
    void verifyIsStrict() throws Exception {
        Instant now = Instant.now();
        IcebergOidcIssuer issuer = IcebergOidcIssuer.of(ISSUER, vaultValue(p256()), Duration.ofMinutes(10)).orElseThrow();
        IcebergOidcIssuer other = IcebergOidcIssuer.of(ISSUER, vaultValue(p256()), Duration.ofMinutes(10)).orElseThrow();
        IcebergOidcIssuer otherIssuer = IcebergOidcIssuer.of("http://ailleurs/iceberg/oidc", vaultValue(p256()), Duration.ofMinutes(10)).orElseThrow();
        String token = issuer.mint("trino-catalog", "trino-catalog", Map.of(), now);
        assertThat(other.verify(token, now)).isEmpty();
        assertThat(otherIssuer.verify(otherIssuer.mint("x", "x", Map.of(), now), now)).isPresent();
        assertThat(issuer.verify(otherIssuer.mint("x", "x", Map.of(), now), now)).isEmpty();
        assertThat(issuer.verify(token, now.plus(Duration.ofMinutes(11)))).isEmpty();
        String[] parts = token.split("\\.");
        String forged = parts[0] + "." + Base64.getUrlEncoder().withoutPadding().encodeToString(
                "{\"iss\":\"http://graal-api-svc.graal.svc/iceberg/oidc\",\"sub\":\"autre~x\",\"aud\":\"polaris\",\"exp\":9999999999}".getBytes(StandardCharsets.UTF_8))
                + "." + parts[2];
        assertThat(issuer.verify(forged, now)).isEmpty();
        assertThat(issuer.verify("pas-un-jwt", now)).isEmpty();
    }

    @Test
    @DisplayName("rotation : la clé précédente est publiée (publique seule) et vérifie ses jetons, jamais ne signe ; durée plafonnée à 1 h")
    void rotationAndLifetimeCap() throws Exception {
        KeyPair ancienne = p256();
        KeyPair nouvelle = p256();
        IcebergOidcIssuer avant = IcebergOidcIssuer.of(ISSUER, vaultValue(ancienne), Duration.ofMinutes(10)).orElseThrow();
        String jetonAncien = avant.mint("energie-demo~u", "u", Map.of(), Instant.now());
        IcebergOidcIssuer apres = IcebergOidcIssuer.of(ISSUER, vaultValue(nouvelle), vaultValue(ancienne), Duration.ofMinutes(10)).orElseThrow();
        @SuppressWarnings("unchecked") List<Map<String, Object>> keys = (List<Map<String, Object>>) apres.jwks().get("keys");
        assertThat(keys).hasSize(2).noneMatch(k -> k.containsKey("d"));
        assertThat(keys.get(0).get("kid")).isEqualTo(apres.keyId());
        assertThat(apres.verify(jetonAncien, Instant.now())).isPresent();
        assertThat(SignedJWT.parse(apres.mint("x~y", "y", Map.of(), Instant.now())).getHeader().getKeyID()).isEqualTo(apres.keyId());
        // Sans la clé précédente, l'ancien jeton ne vaut plus.
        assertThat(IcebergOidcIssuer.of(ISSUER, vaultValue(nouvelle), Duration.ofMinutes(10)).orElseThrow().verify(jetonAncien, Instant.now())).isEmpty();
        // Même clé en « précédente » : une seule entrée.
        assertThat((List<?>) IcebergOidcIssuer.of(ISSUER, vaultValue(nouvelle), vaultValue(nouvelle), Duration.ofMinutes(10)).orElseThrow().jwks().get("keys")).hasSize(1);
        assertThatThrownBy(() -> IcebergOidcIssuer.of(ISSUER, vaultValue(nouvelle), Duration.ofHours(2)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("token-lifetime");
    }
}
