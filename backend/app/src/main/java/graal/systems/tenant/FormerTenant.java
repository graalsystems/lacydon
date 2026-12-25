package graal.systems.tenant;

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

import java.time.Instant;

/** An organization that was deleted: its identifier stays taken, {@code deleted} is when it went. */
public record FormerTenant(String id, Instant deleted) {
}
