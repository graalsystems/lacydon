package graal.systems.iam;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

/** A row read back from the log, and its position (the cursor that designates the page following it). */
public record AuditActionRecord(AuditAction action, AuditActionCursor position) {
}
