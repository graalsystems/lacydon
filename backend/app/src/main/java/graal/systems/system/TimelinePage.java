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

/** Une page de timeline, et le curseur de la suivante ({@code null} sur la dernière). */
public record TimelinePage(List<TimelineActivity> activities, TimelineCursor next) {
}
