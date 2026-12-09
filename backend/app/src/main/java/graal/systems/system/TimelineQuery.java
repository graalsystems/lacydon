package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

/**
 * Une page de la timeline de {@code resourceType}/{@code resourceId} ({@code GET /activities}) :
 * filtrée sur un verbe ({@code activity_type}, facultatif), {@code limit} activités au plus, après
 * {@code after} (facultatif), regroupées ou non ({@code aggregated}).
 */
public record TimelineQuery(String resourceType, String resourceId, String verb, int limit, boolean aggregated, TimelineCursor after) {

    public static final int DEFAULT_LIMIT = 10;
    public static final int MAX_LIMIT = 100;
}
