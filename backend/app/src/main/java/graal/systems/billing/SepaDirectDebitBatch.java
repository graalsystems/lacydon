package graal.systems.billing;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.math.BigDecimal;

/** Un fichier {@code pain.008.001.08} produit : son identifiant de message, ses transactions, son total. */
public record SepaDirectDebitBatch(String messageId, int transactions, BigDecimal total, byte[] xml) {
}
