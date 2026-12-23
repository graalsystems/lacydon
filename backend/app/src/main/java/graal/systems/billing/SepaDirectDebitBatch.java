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

/** A {@code pain.008.001.08} file that was produced: its message id, its transactions, its total. */
public record SepaDirectDebitBatch(String messageId, int transactions, BigDecimal total, byte[] xml) {
}
