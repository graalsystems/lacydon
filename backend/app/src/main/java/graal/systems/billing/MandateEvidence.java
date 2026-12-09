package graal.systems.billing;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

/**
 * La preuve du consentement d'un mandat SEPA signé dans la console : l'adresse du signataire
 * ({@code X-Real-IP}, jamais {@code X-Forwarded-For}, règle 10) et son navigateur.
 */
public record MandateEvidence(String ip, String userAgent) {

    public static MandateEvidence none() {
        return new MandateEvidence(null, null);
    }
}
