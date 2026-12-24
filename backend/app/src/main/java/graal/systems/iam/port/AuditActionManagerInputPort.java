package graal.systems.iam.port;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.iam.AuditAction;
import graal.systems.iam.AuditActionPage;
import graal.systems.iam.AuditActionQuery;
import reactor.core.publisher.Mono;

/**
 * The audit log of actions (R2.4). {@link #record} is only called by the application's single
 * interception point ({@code AuditActionWebFilter}): no permission is checked
 * there, the row describes a request that the security chain has already authenticated.
 */
public interface AuditActionManagerInputPort {

    /** Adds a row. Append-only: no method changes or deletes a row. */
    Mono<Void> record(AuditAction action);

    /** A page of the tenant's log, under {@code /tenant/admin} or {@code /audit/read}. */
    Mono<AuditActionPage> findAuditActions(Tenant tenant, AuditActionQuery query);

    /**
     * F8.10: ALL the rows that pass the filters (at most
     * {@link graal.systems.iam.AuditActionQuery#EXPORT_MAX_ROWS}), from newest to
     * oldest, read by cursor pages — never the whole table in memory. Same permissions as
     * reading, checked BEFORE the first line: the {@code Mono} fails (RBAC refusal) before the
     * response goes out, the returned {@code Flux} only carries the rows.
     */
    Mono<reactor.core.publisher.Flux<AuditAction>> exportAuditActions(Tenant tenant, AuditActionQuery query);
}
