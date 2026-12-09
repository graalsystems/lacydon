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
 * F8.8 (2026-10-11) : la politique de double facteur d'un locataire, appliquee a SON realm Keycloak.
 *
 * @param policy  {@code OFF} (mot de passe seul), {@code ADMINS} (obligatoire pour les Tenant
 *                Administrators), {@code ALL} (obligatoire pour tous les utilisateurs)
 * @param method  {@code OTP} (application TOTP) ou {@code WEBAUTHN} (cle de securite, passkey)
 * @param administrators en lecture : le nombre de comptes soumis au titre de {@code ADMINS}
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
