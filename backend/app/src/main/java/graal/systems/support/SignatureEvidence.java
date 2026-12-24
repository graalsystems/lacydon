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
 * The proof of consent of a SEPA mandate declared on the subscription form: the address of the
 * signatory ({@code X-Real-IP}, never {@code X-Forwarded-For}, rule 10) and their browser. The counterpart,
 * on the support side, of {@code billing.MandateEvidence}.
 */
public record SignatureEvidence(String ip, String userAgent) {

    public static SignatureEvidence none() {
        return new SignatureEvidence(null, null);
    }
}
