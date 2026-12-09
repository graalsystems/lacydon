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
import java.util.Map;

/** Une entrée journalisée d'un modèle servi (F7.5) : ses variables, sa prédiction, son instant. */
public record InferenceSample(String id, String tenantId, String endpointId, String projectId, Instant timestamp,
                              Map<String, Object> features, Object prediction) {
}
