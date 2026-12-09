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
 * Le décompte des activités d'une ressource par jour ({@code TimelineCountResponse} au contrat) :
 * l'intervalle ({@code yyyy-MM-dd}, UTC), le total, et un compte par jour qui en a.
 */
public record TimelineSummary(String minDate, String maxDate, long sumContributions, List<DayCount> days) {

    public record DayCount(String date, long count) {
    }
}
