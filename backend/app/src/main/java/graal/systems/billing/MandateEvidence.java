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
 * The evidence of consent for a SEPA mandate signed in the console: the signer's address
 * ({@code X-Real-IP}, never {@code X-Forwarded-For}, rule 10) and their browser.
 */
public record MandateEvidence(String ip, String userAgent) {

    public static MandateEvidence none() {
        return new MandateEvidence(null, null);
    }
}
