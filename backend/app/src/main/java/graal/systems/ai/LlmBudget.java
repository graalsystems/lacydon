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
 * Le budget de jetons d'un projet : un plafond par jour ou par mois (UTC), et deux réglages de
 * confidentialité. Sans ligne en base, {@code LlmGatewayManager} applique le plafond par défaut de la
 * plateforme, avec masquage.
 *
 * @param period {@link #DAY} ou {@link #MONTH}
 */
public record LlmBudget(String tenantId, String projectId, String period, long tokenLimit, boolean piiMasking,
                        Instant updated) {

    public static final String DAY = "day";
    public static final String MONTH = "month";
}
