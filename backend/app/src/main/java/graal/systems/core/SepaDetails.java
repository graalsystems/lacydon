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
    /** Le titulaire du compte, débiteur nommé sur le mandat (fournisseur manuel, L01 2026-10-10). */
    private String holderName;
    /** La référence unique de mandat (RUM), tirée par {@code POST /stripe/create-setup-intent}. */
    private String mandateReference;
    private java.time.Instant mandateSignedAt;
}
