package graal.systems.iam.domain;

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
import graal.systems.iam.AuditActionRecord;
import graal.systems.iam.adapter.AuditActionRepositoryAdapter;
import graal.systems.iam.port.AuditActionManagerInputPort;
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.RbacService;
import graal.systems.security.rbac.Scope;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.List;

/**
 * Le journal d'audit des actions (R2.4). La lecture est reservee a qui porte {@code /tenant/admin}
 * ou {@code /audit/read} sur le locataire ; l'ecriture n'est faite que par le point d'interception
 * unique de l'application.
 */
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class AuditActionManager implements AuditActionManagerInputPort {

    private final AuditActionRepositoryAdapter auditActionRepositoryAdapter;
    private final RbacService rbacService;

    @Override
    public Mono<Void> record(AuditAction action) {
        return this.auditActionRepositoryAdapter.insert(action);
    }

    @Override
    public Mono<Flux<AuditAction>> exportAuditActions(Tenant tenant, AuditActionQuery query) {
        int page = AuditActionQuery.EXPORT_PAGE;
        Flux<AuditAction> rows = Flux.defer(() -> this.auditActionRepositoryAdapter.find(tenant.getId(), query.withAfter(null), page)
                        .collectList()
                        .expand(previous -> previous.size() < page
                                ? Mono.empty()
                                : this.auditActionRepositoryAdapter.find(tenant.getId(), query.withAfter(previous.getLast().position()), page)
                                        .collectList()
                                        .filter(next -> !next.isEmpty())))
                .concatMapIterable(list -> list)
                .map(AuditActionRecord::action)
                .take(AuditActionQuery.EXPORT_MAX_ROWS);
        return this.rbacService.doIfAnyPermissions(tenant, readScopes(tenant), Mono.just(rows));
    }

    private static List<Scope> readScopes(Tenant tenant) {
        return List.of(
                Scope.of(CommonActions.TENANT, tenant.getId(), CommonActions.TENANT_ADMIN),
                Scope.of(CommonActions.TENANT, tenant.getId(), CommonActions.AUDIT_READ));
    }

    @Override
    public Mono<AuditActionPage> findAuditActions(Tenant tenant, AuditActionQuery query) {
        int limit = Math.clamp(query.limit(), 1, AuditActionQuery.MAX_LIMIT);
        Mono<AuditActionPage> page = this.auditActionRepositoryAdapter.find(tenant.getId(), query, limit + 1)
                .collectList()
                .map(rows -> {
                    List<AuditAction> actions = rows.stream().limit(limit).map(AuditActionRecord::action).toList();
                    // Une ligne de plus que la page : sa presence dit qu'il existe une page suivante.
                    return rows.size() <= limit
                            ? new AuditActionPage(actions, null)
                            : new AuditActionPage(actions, rows.get(limit - 1).position());
                });
        return this.rbacService.doIfAnyPermissions(tenant, readScopes(tenant), page);
    }
}
