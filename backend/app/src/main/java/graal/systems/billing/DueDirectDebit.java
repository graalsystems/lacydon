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
 * A SEPA direct debit to be presented (L01 wave 2, ADR 0038): a {@code pending} transaction of the
 * manual provider, its SEPA payment method (the mandate reference) and its unpaid invoice.
 */
public record DueDirectDebit(Transaction transaction, String mandateReference) {
}
