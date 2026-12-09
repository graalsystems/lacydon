package graal.systems.system.iceberg;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.crypto.ECDSASigner;
import com.nimbusds.jose.jwk.Curve;
import com.nimbusds.jose.jwk.ECKey;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.KeyUse;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import org.apache.commons.lang3.StringUtils;
import org.bouncycastle.asn1.pkcs.PrivateKeyInfo;
import org.bouncycastle.jce.ECNamedCurveTable;
import org.bouncycastle.jce.spec.ECNamedCurveParameterSpec;
import org.bouncycastle.openssl.PEMKeyPair;
import org.bouncycastle.openssl.PEMParser;
import org.bouncycastle.openssl.jcajce.JcaPEMKeyConverter;

import java.io.StringReader;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.interfaces.ECPrivateKey;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECPoint;
import java.security.spec.ECPublicKeySpec;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * L'émetteur OIDC INTERNE de graal-api, le seul que Polaris croit (ADR 0087, qui reprend l'ADR 0084 §2).
 *
 * <p>Pourquoi graal-api et pas Keycloak : un fournisseur par realm de locataire demanderait un
 * redémarrage de Polaris à chaque {@code POST /tenants} (ses tenants OIDC Quarkus sont statiques).
 * graal-api vérifie le jeton du locataire (jeton de run, ADR 0029 §3) et rend un JWT ES256 de 10 min :
 * {@code iss} = l'émetteur, {@code aud=polaris}, {@code sub=<locataire>~<identifiant>} — le nom du
 * principal Polaris de l'appelant, que graal-api crée et dont il pose les rôles (projection du RBAC).
 * Chaque jeton porte {@code roles: ["PRINCIPAL_ROLE:ALL"]} : Polaris active alors TOUS les rôles
 * accordés au principal, et rien de plus (mesuré : un rôle réclamé mais non accordé est refusé, 401).
 * Le client technique ({@code trino-catalog}) a un {@code sub} sans locataire ; graal-api lui-même
 * administre Polaris sous {@link #ADMIN} ({@code root}, le principal que l'outil d'administration de
 * Polaris amorce — aucun secret de Polaris n'existe, l'authentification y est externe seule).</p>
 *
 * <p>Clé DÉDIÉE ({@code ICEBERG_CATALOG_SIGNING_KEY}), P-256, PKCS#8 ou SEC1 en PEM — ou ce PEM en
 * base64 (une valeur de coffre sur une ligne). La clé publique est DÉRIVÉE de la clé privée : il n'y a
 * qu'un secret à poser. Sans clé, l'émetteur n'existe pas (501).</p>
 */
public final class IcebergOidcIssuer {

    /** L'audience des jetons, celle que Polaris exige ({@code QUARKUS_OIDC_TOKEN_AUDIENCE}). */
    public static final String AUDIENCE = "polaris";
    public static final String SCOPE = "polaris";
    /**
     * Le {@code sub} sous lequel graal-api ADMINISTRE Polaris : le principal {@code root}, amorcé par l'outil
     * d'administration (son nom est fixé par l'outil). Aucun autre chemin ne rend ce sujet : un principal de
     * locataire porte toujours {@link #SEP}, le client technique a un nom fixe.
     */
    public static final String ADMIN = "root";
    /** L'{@code azp} des jetons émis ici. */
    public static final String SELF = "graal-api";
    /** La revendication des rôles (Polaris : {@code QUARKUS_OIDC_ROLES_ROLE_CLAIM_PATH=roles}). */
    public static final String ROLES_CLAIM = "roles";
    /** Tous les rôles de principal ACCORDÉS au principal (Polaris), rien de plus. */
    public static final String ALL_ROLES = "PRINCIPAL_ROLE:ALL";
    /** Séparateur locataire / identifiant dans le {@code sub} (et donc dans le nom du principal Polaris). */
    public static final String SEP = "~";
    /** Le préfixe des seules revendications que {@code extra} peut porter (liste blanche). */
    static final String GRAAL_CLAIMS = "graal_";

    /** Plafond de la durée d'un jeton (revue du lot 1, point 11) : au-delà, graal-api refuse de démarrer. */
    public static final Duration MAX_LIFETIME = Duration.ofHours(1);

    private final String issuer;
    private final Duration lifetime;
    private final ECKey jwk;
    private final ECDSASigner signer;
    /** La clé PRÉCÉDENTE (rotation), publique seule : publiée dans le JWKS et acceptée en vérification, jamais en signature. */
    private ECKey previous;

    private IcebergOidcIssuer(String issuer, Duration lifetime, ECPrivateKey privateKey, ECPublicKey publicKey) {
        this.issuer = StringUtils.removeEnd(issuer.trim(), "/");
        if (lifetime == null || lifetime.isNegative() || lifetime.isZero() || lifetime.compareTo(MAX_LIFETIME) > 0) {
            throw new IllegalStateException("graal.iceberg.oidc.token-lifetime vaut " + lifetime + " : attendu entre 1 s et " + MAX_LIFETIME);
        }
        this.lifetime = lifetime;
        try {
            ECKey key = new ECKey.Builder(Curve.P_256, publicKey).privateKey(privateKey)
                    .keyUse(KeyUse.SIGNATURE).algorithm(JWSAlgorithm.ES256).keyIDFromThumbprint().build();
            this.jwk = key;
            this.signer = new ECDSASigner(key);
        } catch (JOSEException e) {
            throw new IllegalStateException("ICEBERG_CATALOG_SIGNING_KEY : clé ES256 inutilisable (" + e.getMessage() + ")", e);
        }
    }

    /**
     * @param issuer   {@code graal.iceberg.oidc.issuer} — la MÊME chaîne que {@code QUARKUS_OIDC_AUTH_SERVER_URL} de Polaris
     * @param key      {@code graal.iceberg.oidc.signing-key}
     * @return vide si la clé OU l'émetteur manquent : l'émetteur n'existe pas (501)
     * @throws IllegalStateException clé posée mais illisible ou hors P-256 : graal-api refuse de démarrer
     */
    public static Optional<IcebergOidcIssuer> of(String issuer, String key, Duration lifetime) {
        return of(issuer, key, null, lifetime);
    }

    /**
     * @param previousKey {@code graal.iceberg.oidc.previous-signing-key} (rotation) : l'ancienne clé, dont la
     *                    partie PUBLIQUE reste dans le JWKS le temps que ses jetons expirent ; vide = aucune
     */
    public static Optional<IcebergOidcIssuer> of(String issuer, String key, String previousKey, Duration lifetime) {
        if (StringUtils.isAnyBlank(issuer, key)) {
            return Optional.empty();
        }
        ECPrivateKey privateKey = parsePrivateKey(key);
        IcebergOidcIssuer i = new IcebergOidcIssuer(issuer, lifetime, privateKey, publicKeyOf(privateKey));
        if (StringUtils.isNotBlank(previousKey)) {
            ECPrivateKey old = parsePrivateKey(previousKey);
            try {
                ECKey p = new ECKey.Builder(Curve.P_256, publicKeyOf(old)).keyUse(KeyUse.SIGNATURE)
                        .algorithm(JWSAlgorithm.ES256).keyIDFromThumbprint().build();
                if (!p.getKeyID().equals(i.keyId())) {
                    i.previous = p;
                }
            } catch (JOSEException e) {
                throw new IllegalStateException("graal.iceberg.oidc.previous-signing-key : clé ES256 inutilisable", e);
            }
        }
        return Optional.of(i);
    }

    public String issuer() {
        return this.issuer;
    }

    public Duration lifetime() {
        return this.lifetime;
    }

    public String keyId() {
        return this.jwk.getKeyID();
    }

    public String tokenEndpoint() {
        return this.issuer + "/token";
    }

    public String jwksUri() {
        return this.issuer + "/jwks";
    }

    /** {@code <issuer>/.well-known/openid-configuration} : {@code issuer} et {@code jwks_uri}, ce que Quarkus OIDC (Polaris) lit. */
    public Map<String, Object> discovery() {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("issuer", this.issuer);
        d.put("jwks_uri", jwksUri());
        d.put("token_endpoint", tokenEndpoint());
        d.put("grant_types_supported", List.of("client_credentials"));
        d.put("response_types_supported", List.of("token"));
        d.put("subject_types_supported", List.of("public"));
        d.put("id_token_signing_alg_values_supported", List.of("ES256"));
        d.put("token_endpoint_auth_methods_supported", List.of("client_secret_post", "client_secret_basic"));
        d.put("scopes_supported", List.of(SCOPE));
        return d;
    }

    /** Le JWKS : les clés PUBLIQUES — la courante, et la précédente pendant une rotation. */
    public Map<String, Object> jwks() {
        List<com.nimbusds.jose.jwk.JWK> keys = new java.util.ArrayList<>();
        keys.add(this.jwk.toPublicJWK());
        if (this.previous != null) {
            keys.add(this.previous);
        }
        return new JWKSet(keys).toJSONObject(true);
    }

    /**
     * Le secret client du Trino dédié d'un entrepôt ({@code client_id = <locataire>~engine-<entrepôt>}) : un HMAC-SHA256 de
     * (locataire, entrepôt, génération) sous une sous-clé HKDF (étiquette {@code engine-secret}) de la clé privée de signature
     * (jamais la clé elle-même). La génération est celle de la ligne de l'entrepôt : elle monte à la reprise d'un moteur
     * arrêté, le Secret du moteur est réécrit, l'ancien secret est refusé. Il ne sort que dans le Secret du moteur, créé par
     * graal-api. Changer la clé de signature l'invalide (le moteur se recrée alors).
     */
    public String engineSecret(String tenantId, String dwhId, int generation) {
        return derive("engine-secret", tenantId, dwhId + "\u0000" + generation);
    }

    /**
     * Le mot de passe du compte d'ÉCRITURE du Trino dédié (sorties {@code table} des jobs SQL, bornées à {@code t_<locataire>}) :
     * une autre sous-clé HKDF (étiquette {@code engine-writer}), rien à stocker ; seul son hachage bcrypt va au Secret du moteur.
     * Il suit la GÉNÉRATION du secret du moteur (ADR 0113, suite 2) et tourne avec lui ; la génération 0 rend le mot de passe
     * d'avant la suite 2 (un moteur jamais tourné le garde, son Secret reste valable).
     */
    public String engineWriterPassword(String tenantId, String dwhId, int generation) {
        return derive("engine-writer", tenantId, generational(dwhId, generation));
    }

    /**
     * Le mot de passe du compte de LECTURE interne ({@code graal_reader}) du Trino dédié : graal-api lit le lac du locataire
     * sous ce compte (SELECT seul, sur {@code t_<locataire>}), APRÈS avoir vérifié {@code /catalog/read} de l'appelant. Autre
     * sous-clé HKDF (étiquette {@code engine-reader}) ; il ne sort jamais de graal-api (seul son hachage bcrypt va au moteur). Il
     * suit la génération comme {@link #engineWriterPassword}.
     */
    public String engineReaderPassword(String tenantId, String dwhId, int generation) {
        return derive("engine-reader", tenantId, generational(dwhId, generation));
    }

    /** Le message d'une dérivation qui suit la génération ; la génération 0 garde celui d'avant la suite 2 de l'ADR 0113. */
    static String generational(String dwhId, int generation) {
        if (generation < 0) {
            throw new IllegalArgumentException("génération négative");
        }
        return generation == 0 ? dwhId : dwhId + "\u0000" + generation;
    }

    /** HKDF-SHA256 (RFC 5869, sans sel, 32 octets) de la clé privée, étiquetée par {@code info}, puis HMAC du message. */
    private String derive(String info, String tenantId, String message) {
        try {
            javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
            mac.init(new javax.crypto.spec.SecretKeySpec(new byte[32], "HmacSHA256"));
            byte[] prk = mac.doFinal(this.jwk.getD().decode());
            mac.init(new javax.crypto.spec.SecretKeySpec(prk, "HmacSHA256"));
            mac.update(info.getBytes(StandardCharsets.UTF_8));
            byte[] subKey = mac.doFinal(new byte[]{1});
            mac.init(new javax.crypto.spec.SecretKeySpec(subKey, "HmacSHA256"));
            byte[] out = mac.doFinal((tenantId + "\u0000" + message).getBytes(StandardCharsets.UTF_8));
            return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(out);
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException("secret du moteur impossible", e);
        }
    }

    /** Le {@code sub} d'un principal de locataire : {@code <locataire>~<identifiant>}. */
    public static String subjectOf(String tenantId, String principalId) {
        return tenantId + SEP + principalId;
    }

    /**
     * Un JWT pour Polaris. {@code extra} : revendications de graal ({@code graal_tenant},
     * {@code graal_run}…), jamais un secret ; elles ne peuvent pas remplacer {@code sub}, {@code aud} ni les rôles.
     */
    public String mint(String subject, String displayName, Map<String, Object> extra, Instant now) {
        if (ADMIN.equals(subject)) {
            // Le principal d'administration de Polaris ne sort QUE par mintAdmin (PolarisClient).
            throw new IllegalArgumentException("le sujet " + ADMIN + " est réservé à l'administration de Polaris");
        }
        return sign(subject, displayName, extra, now);
    }

    /** Le jeton sous lequel graal-api ADMINISTRE Polaris ({@link #ADMIN}) ; seul {@link PolarisClient} l'appelle. */
    String mintAdmin(Instant now) {
        return sign(ADMIN, SELF, Map.of(), now);
    }

    private String sign(String subject, String displayName, Map<String, Object> extra, Instant now) {
        JWTClaimsSet.Builder c = new JWTClaimsSet.Builder()
                .issuer(this.issuer)
                .subject(subject)
                .audience(AUDIENCE)
                .issueTime(Date.from(now))
                .notBeforeTime(Date.from(now.minusSeconds(30)))
                .expirationTime(Date.from(now.plus(this.lifetime)))
                .jwtID(UUID.randomUUID().toString())
                .claim("scope", SCOPE)
                .claim("azp", SELF);
        if (StringUtils.isNotBlank(displayName)) {
            c.claim("name", displayName);
        }
        if (extra != null) {
            // Liste BLANCHE : seules les revendications de graal (graal_*) ; aucune ne remplace ce qui décide
            // chez Polaris (sub, aud, roles…).
            extra.forEach((k, v) -> {
                if (k.startsWith(GRAAL_CLAIMS)) {
                    c.claim(k, v);
                }
            });
        }
        c.claim(ROLES_CLAIM, List.of(ALL_ROLES));
        SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.ES256).keyID(keyId()).type(JOSEObjectType.JWT).build(), c.build());
        try {
            jwt.sign(this.signer);
        } catch (JOSEException e) {
            throw new IllegalStateException("signature du jeton du catalogue impossible", e);
        }
        return jwt.serialize();
    }

    /**
     * Un jeton émis ICI, vérifié : signature (cette clé), émetteur, audience, non expiré. Sert à
     * l'échange de jeton (RFC 8693) par lequel les clients Iceberg Java renouvellent le leur.
     */
    public Optional<com.nimbusds.jwt.JWTClaimsSet> verify(String token, Instant now) {
        try {
            SignedJWT jwt = SignedJWT.parse(token);
            ECKey key = this.previous != null && this.previous.getKeyID().equals(jwt.getHeader().getKeyID()) ? this.previous : this.jwk;
            if (!JWSAlgorithm.ES256.equals(jwt.getHeader().getAlgorithm())
                    || !jwt.verify(new com.nimbusds.jose.crypto.ECDSAVerifier(key.toECPublicKey()))) {
                return Optional.empty();
            }
            JWTClaimsSet c = jwt.getJWTClaimsSet();
            if (!this.issuer.equals(c.getIssuer()) || c.getAudience() == null || !c.getAudience().contains(AUDIENCE)
                    || c.getExpirationTime() == null || !now.isBefore(c.getExpirationTime().toInstant())) {
                return Optional.empty();
            }
            return Optional.of(c);
        } catch (java.text.ParseException | JOSEException e) {
            return Optional.empty();
        }
    }

    // ── Clé ────────────────────────────────────────────────────────────────────────────────────

    static ECPrivateKey parsePrivateKey(String value) {
        String text = value.strip();
        if (!text.contains("-----BEGIN")) {
            byte[] decoded;
            try {
                decoded = Base64.getMimeDecoder().decode(text);
            } catch (IllegalArgumentException e) {
                throw new IllegalStateException("ICEBERG_CATALOG_SIGNING_KEY n'est ni un PEM ni du base64", e);
            }
            String asText = new String(decoded, StandardCharsets.US_ASCII);
            if (asText.contains("-----BEGIN")) {
                text = asText;
            } else {
                return ec(fromPkcs8(decoded));
            }
        }
        try (PEMParser parser = new PEMParser(new StringReader(text))) {
            // `openssl ecparam -genkey` écrit d'abord un bloc EC PARAMETERS : on va jusqu'à la clé.
            Object o = parser.readObject();
            while (o != null && !(o instanceof PEMKeyPair) && !(o instanceof PrivateKeyInfo)) {
                o = parser.readObject();
            }
            JcaPEMKeyConverter converter = new JcaPEMKeyConverter();
            PrivateKey key;
            if (o instanceof PEMKeyPair pair) {
                key = converter.getPrivateKey(withP256IfUnnamed(pair.getPrivateKeyInfo()));
            } else if (o instanceof PrivateKeyInfo info) {
                key = converter.getPrivateKey(info);
            } else {
                throw new IllegalStateException("ICEBERG_CATALOG_SIGNING_KEY : PEM sans clé privée EC");
            }
            return ec(key);
        } catch (java.io.IOException e) {
            throw new IllegalStateException("ICEBERG_CATALOG_SIGNING_KEY : PEM illisible", e);
        }
    }

    /**
     * Une clé SEC1 ({@code EC PRIVATE KEY}) peut omettre ses paramètres de courbe (champ optionnel ;
     * c'est ce qu'écrit {@code JcaPEMWriter} depuis une clé du JDK, sans clé publique non plus) : le
     * JDK refuse alors de la lire. Le scalaire est pris comme clé P-256 — seule courbe acceptée ; si
     * la clé publique est jointe, d·G sur P-256 doit la redonner, sinon c'est une autre courbe : refus.
     */
    private static PrivateKeyInfo withP256IfUnnamed(PrivateKeyInfo info) throws java.io.IOException {
        org.bouncycastle.asn1.ASN1Encodable params = info.getPrivateKeyAlgorithm().getParameters();
        if (params != null && !(params instanceof org.bouncycastle.asn1.ASN1Null)) {
            return info;
        }
        org.bouncycastle.asn1.sec.ECPrivateKey sec1 = org.bouncycastle.asn1.sec.ECPrivateKey.getInstance(info.parsePrivateKey());
        ECNamedCurveParameterSpec p256 = ECNamedCurveTable.getParameterSpec("secp256r1");
        BigInteger d = sec1.getKey();
        if (d.signum() <= 0 || d.compareTo(p256.getN()) >= 0
                || (sec1.getPublicKey() != null && !p256MatchesPublic(p256, sec1))) {
            throw new IllegalStateException("ICEBERG_CATALOG_SIGNING_KEY doit être sur la courbe P-256 (secp256r1)");
        }
        return new PrivateKeyInfo(new org.bouncycastle.asn1.x509.AlgorithmIdentifier(
                org.bouncycastle.asn1.x9.X9ObjectIdentifiers.id_ecPublicKey,
                org.bouncycastle.asn1.sec.SECObjectIdentifiers.secp256r1), sec1);
    }

    private static boolean p256MatchesPublic(ECNamedCurveParameterSpec p256, org.bouncycastle.asn1.sec.ECPrivateKey sec1) {
        try {
            org.bouncycastle.math.ec.ECPoint declared = p256.getCurve().decodePoint(sec1.getPublicKey().getOctets());
            return declared.equals(p256.getG().multiply(sec1.getKey()).normalize());
        } catch (IllegalArgumentException e) {
            return false;   // point hors de P-256
        }
    }

    private static PrivateKey fromPkcs8(byte[] der) {
        try {
            return KeyFactory.getInstance("EC").generatePrivate(new PKCS8EncodedKeySpec(der));
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException("ICEBERG_CATALOG_SIGNING_KEY : DER PKCS#8 EC illisible", e);
        }
    }

    private static ECPrivateKey ec(PrivateKey key) {
        if (!(key instanceof ECPrivateKey ec) || ec.getParams().getCurve().getField().getFieldSize() != 256) {
            throw new IllegalStateException("ICEBERG_CATALOG_SIGNING_KEY doit être une clé EC P-256 (ES256) : "
                    + "openssl genpkey -algorithm EC -pkeyopt ec_paramgen_curve:P-256 | base64 -w0");
        }
        // Une clé d'une autre courbe à 256 bits (secp256k1) serait refusée par Quarkus OIDC (ES256 = P-256) : on vérifie le générateur.
        ECNamedCurveParameterSpec p256 = ECNamedCurveTable.getParameterSpec("secp256r1");
        if (!ec.getParams().getGenerator().getAffineX().equals(p256.getG().normalize().getAffineXCoord().toBigInteger())) {
            throw new IllegalStateException("ICEBERG_CATALOG_SIGNING_KEY doit être sur la courbe P-256 (secp256r1)");
        }
        return ec;
    }

    /** Q = d·G, sur P-256 : la clé publique se déduit de la privée, un seul secret à poser. */
    static ECPublicKey publicKeyOf(ECPrivateKey privateKey) {
        ECNamedCurveParameterSpec p256 = ECNamedCurveTable.getParameterSpec("secp256r1");
        org.bouncycastle.math.ec.ECPoint q = p256.getG().multiply(privateKey.getS()).normalize();
        BigInteger x = q.getAffineXCoord().toBigInteger();
        BigInteger y = q.getAffineYCoord().toBigInteger();
        try {
            return (ECPublicKey) KeyFactory.getInstance("EC").generatePublic(new ECPublicKeySpec(new ECPoint(x, y), privateKey.getParams()));
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException("dérivation de la clé publique ES256 impossible", e);
        }
    }
}
