package graal.systems.support;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

/**
 * La preuve du consentement d'un mandat SEPA déclaré sur le formulaire d'abonnement : l'adresse du
 * signataire ({@code X-Real-IP}, jamais {@code X-Forwarded-For}, règle 10) et son navigateur. Le pendant,
 * côté support, de {@code billing.MandateEvidence}.
 */
public record SignatureEvidence(String ip, String userAgent) {

    public static SignatureEvidence none() {
        return new SignatureEvidence(null, null);
    }
}
