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
        // `name` and `type` are NOT NULL in the database, optional in the contract: a POST without `type`
        // came out as a 500 (`bind(type, null)`, sweep of 2026-10-03). `type` takes the value that the
        // migration gave to existing rows (`job`, job-updates-0.6); a name is required.
        if (graph.getName() == null || graph.getName().isBlank()) {
            return Mono.error(graal.systems.system.StandardErrorCodes.MISSING_PARAMETER.wrapAsException("name"));
        }
        if (graph.getType() == null || graph.getType().isBlank()) {
            graph.setType(DEFAULT_TYPE);
        }
        // 2026-10-30: getUser() returned null for a CLIENT token, "The mapper returned a null value", 500.
        // The owner is the caller, user or client (azp): same fix as for experiments.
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
                // a PATCH "remove /name": NOT NULL in the database, 500 otherwise
                return Mono.error(graal.systems.system.StandardErrorCodes.MISSING_PARAMETER.wrapAsException("name"));
            }
            newGraph.setUpdated(this.instantFactory.now());
            return this.graphRepositoryAdapter.updateGraph(tenant, newGraph);
        })));
    }

    /**
     * Write sweep (2026-10-03): a graph could be modified and deleted by ANY user of the
     * tenant, without an assignment. Now its owner (set at creation), or {@code /tenant/admin}.
     * Creation stays open: the owner there is the caller (an inventoried exception of the sweep).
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
     * 400 {@code LOWCODE_LITERAL_CREDENTIALS} if the graph metadata (where the console and the
     * legacy store the DAG) carries a literal S3 key: it would be stored in clear text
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
