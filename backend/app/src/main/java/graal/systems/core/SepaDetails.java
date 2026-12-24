package graal.systems.core;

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

import lombok.Data;

@Data
public class SepaDetails extends Details {
    private String iban;
    private String bankCode;
    private String country;
    private String branchCode;
    /** The account holder, the debtor named on the mandate (manual provider, L01 2026-10-10). */
    private String holderName;
    /** The unique mandate reference (RUM), drawn by {@code POST /stripe/create-setup-intent}. */
    private String mandateReference;
    private java.time.Instant mandateSignedAt;
}
