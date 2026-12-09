package graal.systems.rest.security;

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

import com.nimbusds.jwt.SignedJWT;
import graal.systems.core.SharedConstants;
import lombok.AllArgsConstructor;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimNames;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.BadJwtException;
import org.springframework.security.oauth2.jwt.JwtException;

import java.text.ParseException;

@AllArgsConstructor
public class CompositeJwtDecoder implements JwtDecoder {

    private final JwtDecoder adminJwtDecoder;
    private final JwtDecoder userJwtDecoder;

    @Override
    public Jwt decode(String token) throws JwtException {
        // BadJwtException, pas JwtException : JwtAuthenticationProvider rend la première en
        // InvalidBearerTokenException (401) et toute autre en AuthenticationServiceException (500).
        // Avant le 2026-10-03, « Authorization: Bearer n-importe-quoi » sortait en 500, et un jeton
        // sans `iss` en NullPointerException.
        String issuer;
        try {
            issuer = SignedJWT.parse(token).getJWTClaimsSet().getStringClaim(JwtClaimNames.ISS);
        } catch (ParseException e) {
            throw new BadJwtException("Can not parse token", e);
        }
        if (issuer == null) {
            throw new BadJwtException("Token without issuer");
        }
        if (issuer.endsWith("/realms/" + SharedConstants.ADMIN_REALM)) {
            return this.adminJwtDecoder.decode(token);
        }
        return this.userJwtDecoder.decode(token);
    }
}
