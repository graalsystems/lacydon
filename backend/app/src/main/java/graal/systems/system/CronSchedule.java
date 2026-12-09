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
     * Rattrapage des échéances manquées (2026-10-06) : {@code none}, {@code last} (défaut, absent = last)
     * ou {@code all}. Voir {@code JobPlanning#fires}.
     */
    private String catchUp;
}
