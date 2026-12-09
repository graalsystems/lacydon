package graal.systems.iam;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

/** Une ligne relue du journal, et sa position (le curseur qui designe la page qui la suit). */
public record AuditActionRecord(AuditAction action, AuditActionCursor position) {
}
