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
 * A page of the timeline of {@code resourceType}/{@code resourceId} ({@code GET /activities}):
 * filtered on a verb ({@code activity_type}, optional), {@code limit} activities at most, after
 * {@code after} (optional), grouped or not ({@code aggregated}).
 */
public record TimelineQuery(String resourceType, String resourceId, String verb, int limit, boolean aggregated, TimelineCursor after) {

    public static final int DEFAULT_LIMIT = 10;
    public static final int MAX_LIMIT = 100;
}
