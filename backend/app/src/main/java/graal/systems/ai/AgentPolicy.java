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
import java.util.List;

/**
 * La politique d'un agent (F8.6, ADR 0080 §6) : un jeton machine du locataire (identité ou Application,
 * par son {@code clientId}), ce qu'il peut appeler, où, à quel rythme, quand, et ce qui attend une
 * validation humaine (F8.5). {@link #revoked()} : refusé à la requête suivante (F8.4).
 *
 * @param allowedOperations motifs d'{@code operationId} ({@code find*}, {@code createRunForJob}, {@code *}) ;
 *                          {@code null} = toutes
 * @param allowedProjects   {@code null} = tous les projets
 * @param activeHours       heures UTC {@code [début, fin)} et jours ISO (1 = lundi) ; {@code null} = toujours
 * @param computeLimits     garde-fous de calcul au lancement d'un run ({@link ComputeLimits}) ; {@code null} = aucun
 *                          (2026-12-05, additif : une politique d'avant se comporte comme avant)
 */
public record AgentPolicy(String id, String tenantId, String principalId, String name, String description,
                          List<String> allowedOperations, List<String> allowedProjects, Integer maxRequestsPerHour,
                          ActiveHours activeHours, List<String> approvalOperations, Instant revoked, String revokedBy,
                          String revokedReason, String createdBy, Instant created, Instant updated, ComputeLimits computeLimits) {

    /** Une politique sans garde-fous de calcul (le constructeur d'avant 2026-12-05). */
    public AgentPolicy(String id, String tenantId, String principalId, String name, String description,
                       List<String> allowedOperations, List<String> allowedProjects, Integer maxRequestsPerHour,
                       ActiveHours activeHours, List<String> approvalOperations, Instant revoked, String revokedBy,
                       String revokedReason, String createdBy, Instant created, Instant updated) {
        this(id, tenantId, principalId, name, description, allowedOperations, allowedProjects, maxRequestsPerHour, activeHours,
                approvalOperations, revoked, revokedBy, revokedReason, createdBy, created, updated, null);
    }

    public record ActiveHours(int from, int to, List<Integer> days) {
    }
}
