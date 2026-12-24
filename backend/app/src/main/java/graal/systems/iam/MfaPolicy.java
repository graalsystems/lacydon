package graal.systems.iam;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.Set;

/**
 * F8.8 (2026-10-11): the two-factor policy of a tenant, applied to THEIR Keycloak realm.
 *
 * @param policy  {@code OFF} (password only), {@code ADMINS} (mandatory for Tenant
 *                Administrators), {@code ALL} (mandatory for all users)
 * @param method  {@code OTP} (TOTP application) or {@code WEBAUTHN} (security key, passkey)
 * @param administrators on read: the number of accounts subject under {@code ADMINS}
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record MfaPolicy(String policy, String method, @JsonProperty("administrators") Integer administrators) {

    public static final String OFF = "OFF";
    public static final String ADMINS = "ADMINS";
    public static final String ALL = "ALL";
    public static final String OTP = "OTP";
    public static final String WEBAUTHN = "WEBAUTHN";
    public static final Set<String> POLICIES = Set.of(OFF, ADMINS, ALL);
    public static final Set<String> METHODS = Set.of(OTP, WEBAUTHN);

    public static MfaPolicy off() {
        return new MfaPolicy(OFF, null, null);
    }
}
