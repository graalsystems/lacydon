package graal.systems.system;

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

import lombok.Data;

import java.time.ZoneId;

@Data
public class CronSchedule implements Schedule {
    private Cron cron;
    private ZoneId timezone = ZoneId.of("Europe/Paris");
    private String infrastructureId;
    private String deviceId;
    /**
     * Catch-up of missed occurrences (2026-10-06): {@code none}, {@code last} (default, absent = last)
     * or {@code all}. See {@code JobPlanning#fires}.
     */
    private String catchUp;
}
