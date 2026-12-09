package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.Graph;
import graal.systems.system.LowCodeCredentials;
import graal.systems.system.adapter.GraphRepositoryAdapter;
import graal.systems.system.port.GraphManagerInputPort;
import graal.systems.core.InternalAuthentication;
import graal.systems.core.Tenant;
import graal.systems.security.rbac.AbstractRbacService;
import graal.systems.core.date.InstantFactory;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class GraphManager implements GraphManagerInputPort {

    private final GraphRepositoryAdapter graphRepositoryAdapter;
    private final InstantFactory instantFactory;
    private final graal.systems.security.rbac.RbacService rbacService;

    @Override
    public Mono<Page<Graph>> findGraphs(Tenant tenant, Pageable pageable, Optional<String> owner, Optional<String> type) {
        return this.graphRepositoryAdapter.findGraphs(tenant, pageable, owner, type);
    }

    @Override
    public Mono<Graph> findGraphById(Tenant tenant, String id) {
        return this.graphRepositoryAdapter.findGraphById(tenant, id);
    }



    static final String DEFAULT_TYPE = "job";

    @Override
    public Mono<Graph> createGraph(Tenant tenant, Graph graph) {
        // `name` et `type` sont NOT NULL en base, facultatifs au contrat : un POST sans `type`
        // sortait en 500 (`bind(type, null)`, balayage du 2026-10-03). `type` prend la valeur que la
        // migration a donnée aux lignes existantes (`job`, job-updates-0.6) ; un nom est exigé.
        if (graph.getName() == null || graph.getName().isBlank()) {
            return Mono.error(graal.systems.system.StandardErrorCodes.MISSING_PARAMETER.wrapAsException("name"));
        }
        if (graph.getType() == null || graph.getType().isBlank()) {
            graph.setType(DEFAULT_TYPE);
        }
        // 2026-10-30 : getUser() rendait null pour un jeton CLIENT, « The mapper returned a null value », 500.
        // Le propriétaire est l'appelant, utilisateur ou client (azp) : même correctif que les expériences.
        return checkGraphCredentials(graph).then(ExperimentManager.callerId())
                .flatMap(owner -> {
                    Instant now = this.instantFactory.now();
                    graph.setUpdated(now);
                    graph.setCreated(now);
                    graph.setId(UUID.randomUUID().toString());
                    graph.setOwner(owner);
                    return this.graphRepositoryAdapter.createGraph(tenant, graph);
                });
    }

    @Override
    public Mono<Graph> updateGraph(Tenant tenant, Graph oldGraph, Graph newGraph) {
        return asOwnerOrTenantAdministrator(tenant, oldGraph, checkGraphCredentials(newGraph).then(Mono.defer(() -> {
            if (newGraph.getName() == null || newGraph.getName().isBlank()) {
                // un PATCH « remove /name » : NOT NULL en base, 500 sinon
                return Mono.error(graal.systems.system.StandardErrorCodes.MISSING_PARAMETER.wrapAsException("name"));
            }
            newGraph.setUpdated(this.instantFactory.now());
            return this.graphRepositoryAdapter.updateGraph(tenant, newGraph);
        })));
    }

    /**
     * Balayage des écritures (2026-10-03) : un graphe se modifiait et se supprimait par TOUT utilisateur du
     * locataire, sans affectation. Désormais son propriétaire (posé à la création), ou {@code /tenant/admin}.
     * La création reste ouverte : le propriétaire y est l'appelant (exception inventoriée du balayage).
     */
    private <T> Mono<T> asOwnerOrTenantAdministrator(Tenant tenant, Graph graph, Mono<T> work) {
        return ReactiveSecurityContextHolder.getContext()
                .map(SecurityContext::getAuthentication)
                .filter(InternalAuthentication.class::isInstance)
                .mapNotNull(a -> AbstractRbacService.principalIdOf((InternalAuthentication) a))
                .map(caller -> caller.equals(graph.getOwner()))
                .defaultIfEmpty(false)
                .flatMap(owner -> owner ? work
                        : this.rbacService.doIfPermission(tenant, graal.systems.security.rbac.CommonActions.TENANT, tenant.getId(),
                        graal.systems.security.rbac.CommonActions.TENANT_ADMIN, work));
    }

    /**
     * 400 {@code LOWCODE_LITERAL_CREDENTIALS} si les métadonnées du graphe (où la console et le
     * legacy rangent le DAG) portent une clé S3 littérale : elle serait stockée en clair
     * (fix/lowcode-definition, 2026-09-29).
     */
    static Mono<Void> checkGraphCredentials(Graph graph) {
        return Mono.fromRunnable(() -> {
            if (graph.getMetadata() != null) {
                LowCodeCredentials.check(graph.getMetadata().any(), "graph metadata");
            }
        });
    }

    @Override
    public Mono<Graph> deleteGraphById(Tenant tenant, String id) {
        return findGraphById(tenant, id)
                .flatMap(r -> asOwnerOrTenantAdministrator(tenant, r, Mono.defer(() -> this.graphRepositoryAdapter.deleteGraph(tenant, r)
                        .thenReturn(r))));
    }
}
