package graal.systems.ai;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.time.Instant;

/**
 * The token budget of a project: a cap per day or per month (UTC), and two privacy
 * settings. Without a row in the database, {@code LlmGatewayManager} applies the platform's default
 * cap, with masking.
 *
 * @param period {@link #DAY} or {@link #MONTH}
 */
public record LlmBudget(String tenantId, String projectId, String period, long tokenLimit, boolean piiMasking,
                        Instant updated) {

    public static final String DAY = "day";
    public static final String MONTH = "month";
}
