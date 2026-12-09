package graal.systems.ai;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.util.Map;

/**
 * Un lancement de run, tel que les garde-fous de calcul le jugent (2026-12-05) : le principal, le job, et ce que le
 * run demande réellement, une fois le type d'instance choisi au lancement appliqué.
 *
 * @param instanceTypes  les types d'instance de TOUS les pods du run et leur nombre
 * @param continuous     job continu : aucune échéance
 * @param timeoutSeconds l'échéance du run (le délai du job) ; jamais {@code null} pour un job non continu
 */
public record RunLaunch(String tenantId, String principalId, String jobId, String projectId, String jobType,
                        Map<String, Integer> instanceTypes, boolean continuous, Long timeoutSeconds) {
}
