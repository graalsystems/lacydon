package graal.systems.iam.adapter;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.iam.AuditAction;
import graal.systems.iam.AuditActionQuery;
import graal.systems.iam.AuditActionRecord;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * The storage of the audit log of actions: {@code s_iam.audit_action}. <strong>Append-only
 * </strong> — no update, no deletion, and this is deliberate: a log that can be
 * rewritten proves nothing.
 */
public interface AuditActionRepositoryAdapter {

    Mono<Void> insert(AuditAction action);

    /**
     * The tenant's rows that pass the filters, from newest to oldest,
     * strictly after {@code query.after()} if it is set, at most {@code limit}.
     */
    Flux<AuditActionRecord> find(String tenantId, AuditActionQuery query, int limit);
}
