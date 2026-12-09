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
 * Un prélèvement SEPA à présenter (L01 vague 2, ADR 0038) : une transaction {@code pending} du
 * fournisseur manuel, son moyen de paiement SEPA (la référence du mandat) et sa facture impayée.
 */
public record DueDirectDebit(Transaction transaction, String mandateReference) {
}
