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
 * graal-api's INTERNAL OIDC issuer, the only one Polaris trusts (ADR 0087, which takes over ADR 0084 §2).
 *
 * <p>Why graal-api and not Keycloak: a provider per tenant realm would require a
 * Polaris restart on every {@code POST /tenants} (its Quarkus OIDC tenants are static).
 * graal-api verifies the tenant's token (run token, ADR 0029 §3) and returns a 10-min ES256 JWT:
 * {@code iss} = the issuer, {@code aud=polaris}, {@code sub=<tenant>~<identifier>} — the name of the
 * caller's Polaris principal, which graal-api creates and whose roles it sets (projection of the RBAC).
 * Each token carries {@code roles: ["PRINCIPAL_ROLE:ALL"]}: Polaris then activates ALL the roles
 * granted to the principal, and nothing more (measured: a role claimed but not granted is refused, 401).
 * The technical client ({@code trino-catalog}) has a {@code sub} without a tenant; graal-api itself
 * administers Polaris under {@link #ADMIN} ({@code root}, the principal that the Polaris administration tool
 * bootstraps — no Polaris secret exists, authentication there is external only).</p>
 *
 * <p>DEDICATED key ({@code ICEBERG_CATALOG_SIGNING_KEY}), P-256, PKCS#8 or SEC1 as PEM — or that PEM in
 * base64 (a vault value on one line). The public key is DERIVED from the private key: there is
 * only one secret to set. Without a key, the issuer does not exist (501).</p>
 */
public final class IcebergOidcIssuer {

    /** The audience of the tokens, the one Polaris requires ({@code QUARKUS_OIDC_TOKEN_AUDIENCE}). */
    public static final String AUDIENCE = "polaris";
    public static final String SCOPE = "polaris";
    /**
     * The audience of a RUN token while the reads of the lake are governed (ADR 0136): Polaris refuses it, only graal-api's
     * relay accepts it. Without it, the run would reach Polaris around the rules.
     */
    public static final String RELAY_AUDIENCE = "graal-polaris-relay";
    /**
     * The {@code sub} under which graal-api ADMINISTERS Polaris: the {@code root} principal, bootstrapped by the
     * administration tool (its name is set by the tool). No other path yields this subject: a tenant
     * principal always carries {@link #SEP}, the technical client has a fixed name.
     */
    public static final String ADMIN = "root";
    /** The {@code azp} of the tokens issued here. */
    public static final String SELF = "graal-api";
    /** The roles claim (Polaris: {@code QUARKUS_OIDC_ROLES_ROLE_CLAIM_PATH=roles}). */
    public static final String ROLES_CLAIM = "roles";
    /** All the principal roles GRANTED to the principal (Polaris), nothing more. */
    public static final String ALL_ROLES = "PRINCIPAL_ROLE:ALL";
    /** Tenant / identifier separator in the {@code sub} (and hence in the name of the Polaris principal). */
    public static final String SEP = "~";
    /** The prefix of the only claims that {@code extra} may carry (allowlist). */
    static final String GRAAL_CLAIMS = "graal_";

    /** Ceiling on the lifetime of a token (review of lot 1, point 11): beyond it, graal-api refuses to start. */
    public static final Duration MAX_LIFETIME = Duration.ofHours(1);

    private final String issuer;
    private final Duration lifetime;
    private final ECKey jwk;
    private final ECDSASigner signer;
    /** The PREVIOUS key (rotation), public only: published in the JWKS and accepted for verification, never for signing. */
    private ECKey previous;

    private IcebergOidcIssuer(String issuer, Duration lifetime, ECPrivateKey privateKey, ECPublicKey publicKey) {
        this.issuer = StringUtils.removeEnd(issuer.trim(), "/");
        if (lifetime == null || lifetime.isNegative() || lifetime.isZero() || lifetime.compareTo(MAX_LIFETIME) > 0) {
            throw new IllegalStateException("graal.iceberg.oidc.token-lifetime is " + lifetime + ": expected between 1 s and " + MAX_LIFETIME);
        }
        this.lifetime = lifetime;
        try {
            ECKey key = new ECKey.Builder(Curve.P_256, publicKey).privateKey(privateKey)
                    .keyUse(KeyUse.SIGNATURE).algorithm(JWSAlgorithm.ES256).keyIDFromThumbprint().build();
            this.jwk = key;
            this.signer = new ECDSASigner(key);
        } catch (JOSEException e) {
            throw new IllegalStateException("ICEBERG_CATALOG_SIGNING_KEY: unusable ES256 key (" + e.getMessage() + ")", e);
        }
    }

    /**
     * @param issuer   {@code graal.iceberg.oidc.issuer} — the SAME string as Polaris's
     *                 {@code QUARKUS_OIDC_AUTH_SERVER_URL}
     * @param key      {@code graal.iceberg.oidc.signing-key}
     * @return empty if the key OR the issuer is missing: the issuer does not exist (501)
     * @throws IllegalStateException key set but unreadable or not P-256: graal-api refuses to start
     */
    public static Optional<IcebergOidcIssuer> of(String issuer, String key, Duration lifetime) {
        return of(issuer, key, null, lifetime);
    }

    /**
     * @param previousKey {@code graal.iceberg.oidc.previous-signing-key} (rotation): the old key, whose
     *                    PUBLIC part stays in the JWKS while its tokens expire; empty = none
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
                throw new IllegalStateException("graal.iceberg.oidc.previous-signing-key: unusable ES256 key", e);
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

    /** {@code <issuer>/.well-known/openid-configuration}: {@code issuer} and {@code jwks_uri}, what Quarkus OIDC (Polaris) reads. */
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

    /** The JWKS: the PUBLIC keys — the current one, and the previous one during a rotation. */
    public Map<String, Object> jwks() {
        List<com.nimbusds.jose.jwk.JWK> keys = new java.util.ArrayList<>();
        keys.add(this.jwk.toPublicJWK());
        if (this.previous != null) {
            keys.add(this.previous);
        }
        return new JWKSet(keys).toJSONObject(true);
    }

    /**
     * The client secret of the dedicated Trino of a warehouse ({@code client_id = <tenant>~engine-<warehouse>}): an
     * HMAC-SHA256 of (tenant, warehouse, generation) under an HKDF subkey (label {@code engine-secret}) of the
     * private
     * signing key (never the key itself). The generation is that of the warehouse row: it goes up when a stopped
     * engine is
     * resumed, the engine's Secret is rewritten, the old secret is refused. It only goes out in the engine's Secret,
     * created
     * by graal-api. Changing the signing key invalidates it (the engine is then recreated).
     */
    public String engineSecret(String tenantId, String dwhId, int generation) {
        return derive("engine-secret", tenantId, dwhId + "\u0000" + generation);
    }

    /**
     * The password of the WRITE account of the dedicated Trino ({@code table} outputs of SQL jobs, bounded to
     * {@code t_<tenant>}): another HKDF subkey (label {@code engine-writer}), nothing to store; only its bcrypt hash
     * goes
     * to the engine's Secret. It follows the GENERATION of the engine secret (ADR 0113, follow-up 2) and rotates
     * with it;
     * generation 0 gives the password from before follow-up 2 (a never-rotated engine keeps it, its Secret stays
     * valid).
     */
    public String engineWriterPassword(String tenantId, String dwhId, int generation) {
        return derive("engine-writer", tenantId, generational(dwhId, generation));
    }

    /**
     * The password of the internal READ account ({@code graal_reader}) of the dedicated Trino: graal-api reads the
     * tenant's
     * datalake under this account (SELECT only, on {@code t_<tenant>}), AFTER checking the caller's {@code
     * /catalog/read}.
     * Another HKDF subkey (label {@code engine-reader}); it never leaves graal-api (only its bcrypt hash goes to the
     * engine).
     * It follows the generation like {@link #engineWriterPassword}.
     */
    public String engineReaderPassword(String tenantId, String dwhId, int generation) {
        return derive("engine-reader", tenantId, generational(dwhId, generation));
    }

    /**
     * The key the dedicated Trino of a warehouse puts in each question it asks graal-api before a read (ADR 0133): another
     * HKDF subkey (label {@code engine-decisions}), for one tenant, one warehouse, one generation.
     */
    public String engineDecisionKey(String tenantId, String dwhId, int generation) {
        return derive("engine-decisions", tenantId, generational(dwhId, generation));
    }

    /**
     * The message of a derivation that follows the generation; generation 0 keeps the one from before follow-up 2 of
     * ADR 0113.
     */
    static String generational(String dwhId, int generation) {
        if (generation < 0) {
            throw new IllegalArgumentException("negative generation");
        }
        return generation == 0 ? dwhId : dwhId + "\u0000" + generation;
    }

    /**
     * HKDF-SHA256 (RFC 5869, without salt, 32 bytes) of the private key, labeled by {@code info}, then HMAC of the
     * message.
     */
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
            throw new IllegalStateException("cannot derive the engine secret", e);
        }
    }

    /** The {@code sub} of a tenant principal: {@code <tenant>~<identifier>}. */
    public static String subjectOf(String tenantId, String principalId) {
        return tenantId + SEP + principalId;
    }

    /**
     * A JWT for Polaris. {@code extra}: graal claims ({@code graal_tenant},
     * {@code graal_run}…), never a secret; they cannot replace {@code sub}, {@code aud} or the roles.
     */
    public String mint(String subject, String displayName, Map<String, Object> extra, Instant now) {
        if (ADMIN.equals(subject)) {
            // The Polaris administration principal ONLY goes out through mintAdmin (PolarisClient).
            throw new IllegalArgumentException("the subject " + ADMIN + " is reserved for the administration of Polaris");
        }
        return sign(subject, displayName, extra, now);
    }

    /** The same token for the same principal, which the relay alone accepts ({@link #RELAY_AUDIENCE}). */
    public String mintForRelay(String subject, String displayName, Map<String, Object> extra, Instant now) {
        if (ADMIN.equals(subject)) {
            throw new IllegalArgumentException("the subject " + ADMIN + " is reserved for the administration of Polaris");
        }
        return sign(RELAY_AUDIENCE, subject, displayName, extra, now);
    }

    /**
     * The token the relay sends to Polaris in the place of a relay-only one, already {@linkplain #verifyRun verified}: the
     * same principal and the same {@code graal_*} claims, the audience Polaris requires. It never goes back to the run.
     */
    String forPolaris(JWTClaimsSet relayOnly, Instant now) {
        Object name = relayOnly.getClaim("name");
        return mint(relayOnly.getSubject(), name == null ? null : name.toString(), relayOnly.getClaims(), now);
    }

    /** The token under which graal-api ADMINISTERS Polaris ({@link #ADMIN}); only {@link PolarisClient} calls it. */
    String mintAdmin(Instant now) {
        return sign(ADMIN, SELF, Map.of(), now);
    }

    private String sign(String subject, String displayName, Map<String, Object> extra, Instant now) {
        return sign(AUDIENCE, subject, displayName, extra, now);
    }

    private String sign(String audience, String subject, String displayName, Map<String, Object> extra, Instant now) {
        JWTClaimsSet.Builder c = new JWTClaimsSet.Builder()
                .issuer(this.issuer)
                .subject(subject)
                .audience(audience)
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
            // ALLOWlist: only graal's claims (graal_*); none replaces what decides
            // in Polaris (sub, aud, roles…).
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
            throw new IllegalStateException("unable to sign the catalog token", e);
        }
        return jwt.serialize();
    }

    /**
     * A token issued HERE, verified: signature (this key), issuer, audience, not expired. Used for
     * the token exchange (RFC 8693) by which Java Iceberg clients renew theirs.
     */
    public Optional<com.nimbusds.jwt.JWTClaimsSet> verify(String token, Instant now) {
        return verify(token, now, List.of(AUDIENCE));
    }

    /**
     * Like {@link #verify}, for what graal-api itself accepts from a run: the token Polaris accepts, or the relay-only one.
     */
    Optional<JWTClaimsSet> verifyRun(String token, Instant now) {
        return verify(token, now, List.of(AUDIENCE, RELAY_AUDIENCE));
    }

    private Optional<JWTClaimsSet> verify(String token, Instant now, List<String> audiences) {
        try {
            SignedJWT jwt = SignedJWT.parse(token);
            ECKey key = this.previous != null && this.previous.getKeyID().equals(jwt.getHeader().getKeyID()) ? this.previous : this.jwk;
            if (!JWSAlgorithm.ES256.equals(jwt.getHeader().getAlgorithm())
                    || !jwt.verify(new com.nimbusds.jose.crypto.ECDSAVerifier(key.toECPublicKey()))) {
                return Optional.empty();
            }
            JWTClaimsSet c = jwt.getJWTClaimsSet();
            if (!this.issuer.equals(c.getIssuer()) || c.getAudience() == null || audiences.stream().noneMatch(c.getAudience()::contains)
                    || c.getExpirationTime() == null || !now.isBefore(c.getExpirationTime().toInstant())) {
                return Optional.empty();
            }
            return Optional.of(c);
        } catch (java.text.ParseException | JOSEException e) {
            return Optional.empty();
        }
    }

    // ── Key ────────────────────────────────────────────────────────────────────────────────────

    static ECPrivateKey parsePrivateKey(String value) {
        String text = value.strip();
        if (!text.contains("-----BEGIN")) {
            byte[] decoded;
            try {
                decoded = Base64.getMimeDecoder().decode(text);
            } catch (IllegalArgumentException e) {
                throw new IllegalStateException("ICEBERG_CATALOG_SIGNING_KEY is neither a PEM nor base64", e);
            }
            String asText = new String(decoded, StandardCharsets.US_ASCII);
            if (asText.contains("-----BEGIN")) {
                text = asText;
            } else {
                return ec(fromPkcs8(decoded));
            }
        }
        try (PEMParser parser = new PEMParser(new StringReader(text))) {
            // `openssl ecparam -genkey` first writes an EC PARAMETERS block: we go on to the key.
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
                throw new IllegalStateException("ICEBERG_CATALOG_SIGNING_KEY: PEM without an EC private key");
            }
            return ec(key);
        } catch (java.io.IOException e) {
            throw new IllegalStateException("ICEBERG_CATALOG_SIGNING_KEY: unreadable PEM", e);
        }
    }

    /**
     * A SEC1 key ({@code EC PRIVATE KEY}) may omit its curve parameters (optional field;
     * this is what {@code JcaPEMWriter} writes from a JDK key, without a public key either): the
     * JDK then refuses to read it. The scalar is taken as a P-256 key — the only accepted curve; if
     * the public key is attached, d·G on P-256 must give it back, otherwise it is another curve: refusal.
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
            throw new IllegalStateException("ICEBERG_CATALOG_SIGNING_KEY must be on the P-256 curve (secp256r1)");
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
            return false;   // point not on P-256
        }
    }

    private static PrivateKey fromPkcs8(byte[] der) {
        try {
            return KeyFactory.getInstance("EC").generatePrivate(new PKCS8EncodedKeySpec(der));
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException("ICEBERG_CATALOG_SIGNING_KEY: unreadable DER PKCS#8 EC", e);
        }
    }

    private static ECPrivateKey ec(PrivateKey key) {
        if (!(key instanceof ECPrivateKey ec) || ec.getParams().getCurve().getField().getFieldSize() != 256) {
            throw new IllegalStateException("ICEBERG_CATALOG_SIGNING_KEY must be an EC P-256 key (ES256): "
                    + "openssl genpkey -algorithm EC -pkeyopt ec_paramgen_curve:P-256 | base64 -w0");
        }
        // A key of another 256-bit curve (secp256k1) would be refused by Quarkus OIDC (ES256 = P-256): we check the generator.
        ECNamedCurveParameterSpec p256 = ECNamedCurveTable.getParameterSpec("secp256r1");
        if (!ec.getParams().getGenerator().getAffineX().equals(p256.getG().normalize().getAffineXCoord().toBigInteger())) {
            throw new IllegalStateException("ICEBERG_CATALOG_SIGNING_KEY must be on the P-256 curve (secp256r1)");
        }
        return ec;
    }

    /** Q = d·G, on P-256: the public key is deduced from the private one, a single secret to set. */
    static ECPublicKey publicKeyOf(ECPrivateKey privateKey) {
        ECNamedCurveParameterSpec p256 = ECNamedCurveTable.getParameterSpec("secp256r1");
        org.bouncycastle.math.ec.ECPoint q = p256.getG().multiply(privateKey.getS()).normalize();
        BigInteger x = q.getAffineXCoord().toBigInteger();
        BigInteger y = q.getAffineYCoord().toBigInteger();
        try {
            return (ECPublicKey) KeyFactory.getInstance("EC").generatePublic(new ECPublicKeySpec(new ECPoint(x, y), privateKey.getParams()));
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException("unable to derive the ES256 public key", e);
        }
    }
}
