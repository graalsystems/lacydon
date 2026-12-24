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
 * The tokens that graal-api presents to the platform Trino (chart {@code deploy/graal},
 * {@code trino.jwt}): HS256, key {@code TRINO_JWT_KEY} (base64, at least 32 bytes), subject
 * {@code graal-api} — the only user Trino authenticates. Short lifetime: one token per
 * connection, it is never kept.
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
            throw new IllegalStateException("GRAAL_DATAWAREHOUSE_TRINO_JWT_KEY is not base64 (key TRINO_JWT_KEY of Infisical /app)", e);
        }
        if (decoded.length < 32) {
            throw new IllegalStateException("GRAAL_DATAWAREHOUSE_TRINO_JWT_KEY is missing or too short (at least 32 bytes once decoded): "
                    + "set TRINO_JWT_KEY in Infisical /app (backend/ENV.md)");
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
            throw new IllegalStateException("unable to sign the Trino token", e);
        }
        return jwt.serialize();
    }
}
