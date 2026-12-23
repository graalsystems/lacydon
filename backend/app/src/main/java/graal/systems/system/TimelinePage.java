package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.util.List;

/** A timeline page, and the cursor of the next one ({@code null} on the last). */
public record TimelinePage(List<TimelineActivity> activities, TimelineCursor next) {
}
