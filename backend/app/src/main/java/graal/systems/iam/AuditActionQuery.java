package graal.systems.iam;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import lombok.Builder;

import java.time.Instant;

/**
 * The filters of {@code GET /audit/actions}. All optional; {@code after} is the position
 * decoded from the cursor (the last row of the previous page), {@code limit} the page size.
 */
@Builder
public record AuditActionQuery(
        Instant from,
        Instant to,
        String principalType,
        String principalId,
        String projectId,
        String action,
        String result,
        /* F8.10 : HUMAN, AGENT ou DEVICE. */
        String actor,
        /* F8.10 : READ ou WRITE. */
        String kind,
        /* 2026-12-05: the external reference set when a run is launched. */
        String externalRef,
        AuditActionCursor after,
        int limit) {

    public static final int DEFAULT_LIMIT = 50;

    /** The same query, from {@code start} on (null: from the first row). */
    public AuditActionQuery withFrom(Instant start) {
        return new AuditActionQuery(start, to, principalType, principalId, projectId, action, result, actor, kind, externalRef, after, limit);
    }

    /** The same query, resumed after {@code cursor} (null: from the beginning). */
    public AuditActionQuery withAfter(AuditActionCursor cursor) {
        return new AuditActionQuery(from, to, principalType, principalId, projectId, action, result, actor, kind, externalRef, cursor, limit);
    }
    public static final int MAX_LIMIT = 200;
    /** Size of the pages that an export chains (it re-reads by cursor, never all in memory). */
    public static final int EXPORT_PAGE = 500;
    /** Ceiling of an export: beyond it, the caller narrows the {@code from}/{@code to} window. */
    public static final int EXPORT_MAX_ROWS = 100_000;
}
