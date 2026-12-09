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
 * Le stockage du journal d'audit des actions : {@code s_iam.audit_action}. <strong>En ajout
 * seul</strong> — pas de mise a jour, pas de suppression, et c'est voulu : un journal qu'on peut
 * reecrire ne prouve rien.
 */
public interface AuditActionRepositoryAdapter {

    Mono<Void> insert(AuditAction action);

    /**
     * Les lignes du locataire qui passent les filtres, de la plus recente a la plus ancienne,
     * strictement apres {@code query.after()} s'il est pose, au plus {@code limit}.
     */
    Flux<AuditActionRecord> find(String tenantId, AuditActionQuery query, int limit);
}
