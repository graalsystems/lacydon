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
 * The policy of an agent (F8.6, ADR 0080 §6): a machine token of the tenant (identity or Application,
 * by its {@code clientId}), what it can call, where, at what rate, when, and what awaits
 * human approval (F8.5). {@link #revoked()}: refused on the next request (F8.4).
 *
 * @param allowedOperations {@code operationId} patterns ({@code find*}, {@code createRunForJob}, {@code *});
 *                          {@code null} = all
 * @param allowedProjects   {@code null} = all projects
 * @param activeHours       UTC hours {@code [start, end)} and ISO days (1 = Monday); {@code null} = always
 * @param computeLimits     compute guardrails when a run is launched ({@link ComputeLimits}); {@code null} =
 *                          none (2026-12-05, additive: an earlier policy behaves as before)
 */
public record AgentPolicy(String id, String tenantId, String principalId, String name, String description,
                          List<String> allowedOperations, List<String> allowedProjects, Integer maxRequestsPerHour,
                          ActiveHours activeHours, List<String> approvalOperations, Instant revoked, String revokedBy,
                          String revokedReason, String createdBy, Instant created, Instant updated, ComputeLimits computeLimits) {

    /** A policy without compute guardrails (the constructor from before 2026-12-05). */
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
