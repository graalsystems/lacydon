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

import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimNames;
import org.springframework.security.oauth2.jwt.JwtClaimValidator;
import org.springframework.security.oauth2.jwt.JwtIssuerValidator;
import org.springframework.util.Assert;

import java.util.List;
import java.util.function.Predicate;

public class JwtMultiIssuersValidator implements OAuth2TokenValidator<Jwt> {

    private final JwtClaimValidator<Object> validator;

    /**
     * Constructs a {@link JwtIssuerValidator} using the provided parameters
     *
     * @param issuers - The issuers that each {@link Jwt} should have.
     */
    public JwtMultiIssuersValidator(List<String> issuers) {
        Assert.notNull(issuers, "issuer cannot be null");

        Predicate<Object> testClaimValue = (claimValue) -> (claimValue != null) && issuers.contains(claimValue.toString());
        this.validator = new JwtClaimValidator<>(JwtClaimNames.ISS, testClaimValue);
    }

    @Override
    public OAuth2TokenValidatorResult validate(Jwt token) {
        Assert.notNull(token, "token cannot be null");
        return this.validator.validate(token);
    }
}
