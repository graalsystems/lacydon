package graal.systems.system.sql;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;

import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;

/**
 * Les jetons que graal-api présente au Trino de la plateforme (chart {@code deploy/graal},
 * {@code trino.jwt}) : HS256, clé {@code TRINO_JWT_KEY} (base64, au moins 32 octets), sujet
 * {@code graal-api} — le seul utilisateur que Trino authentifie. Durée courte : un jeton par
 * connexion, il n'est jamais conservé.
 */
public final class TrinoTokens {

    public static final String PRINCIPAL = "graal-api";
    static final Duration LIFETIME = Duration.ofMinutes(5);

    private final byte[] key;
    private final String issuer;
    private final String audience;

    public TrinoTokens(String base64Key, String issuer, String audience) {
        byte[] decoded;
        try {
            decoded = Base64.getMimeDecoder().decode(base64Key == null ? "" : base64Key.strip());
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("GRAAL_DATAWAREHOUSE_TRINO_JWT_KEY n'est pas du base64 (clé TRINO_JWT_KEY d'Infisical /app)", e);
        }
        if (decoded.length < 32) {
            throw new IllegalStateException("GRAAL_DATAWAREHOUSE_TRINO_JWT_KEY est absente ou trop courte (au moins 32 octets une fois décodée) : "
                    + "poser TRINO_JWT_KEY dans Infisical /app (backend/ENV.md)");
        }
        this.key = decoded;
        this.issuer = issuer;
        this.audience = audience;
    }

    public String mint(Instant now) {
        JWTClaimsSet claims = new JWTClaimsSet.Builder()
                .subject(PRINCIPAL)
                .issuer(this.issuer)
                .audience(this.audience)
                .issueTime(Date.from(now))
                .expirationTime(Date.from(now.plus(LIFETIME)))
                .build();
        SignedJWT jwt = new SignedJWT(new JWSHeader(JWSAlgorithm.HS256), claims);
        try {
            jwt.sign(new MACSigner(this.key));
        } catch (JOSEException e) {
            throw new IllegalStateException("signature du jeton Trino impossible", e);
        }
        return jwt.serialize();
    }
}
