package graal.systems.billing;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.time.Instant;

/**
 * An ACTIVE SEPA mandate, as the direct debit file needs it (ADR 0036, 0038): the IBAN is
 * OPENED (unsealed) in it; it never leaves graal-api other than in the {@code pain.008} file
 * downloaded by the platform administrator.
 */
public record SepaMandate(String reference, String holderName, String iban, Instant signedAt, Instant firstCollectionAt) {

    @Override
    public String toString() {
        // Never the IBAN in a log.
        return "SepaMandate[" + this.reference + "]";
    }
}
