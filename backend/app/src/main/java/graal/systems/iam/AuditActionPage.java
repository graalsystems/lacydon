package graal.systems.iam;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.util.List;

/**
 * A page of the log. {@code next} is the cursor of the next page, {@code null} on the
 * last one: it goes in the {@code X-Cursor} header, as for the logs of a run.
 */
public record AuditActionPage(List<AuditAction> actions, AuditActionCursor next) {
}
