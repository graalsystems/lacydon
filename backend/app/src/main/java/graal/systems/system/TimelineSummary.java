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

/**
 * The count of a resource's activities per day ({@code TimelineCountResponse} in the contract):
 * the interval ({@code yyyy-MM-dd}, UTC), the total, and one count per day that has any.
 */
public record TimelineSummary(String minDate, String maxDate, long sumContributions, List<DayCount> days) {

    public record DayCount(String date, long count) {
    }
}
