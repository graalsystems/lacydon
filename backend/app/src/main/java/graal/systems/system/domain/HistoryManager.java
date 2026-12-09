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

import graal.systems.system.ResourceHistory;
import graal.systems.system.Result;
import graal.systems.system.SearchHistory;
import graal.systems.system.adapter.ResourceHistoryRepositoryAdapter;
import graal.systems.system.adapter.SearchHistoryRepositoryAdapter;
import graal.systems.system.port.HistoryManagerInputPort;
import graal.systems.core.InternalAuthentication;
import graal.systems.core.Tenant;
import graal.systems.core.User;
import graal.systems.core.date.InstantFactory;
import graal.systems.security.rbac.RbacService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.UUID;

@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__({@Autowired, @Lazy}))
public class HistoryManager implements HistoryManagerInputPort {

    private final SearchHistoryRepositoryAdapter searchHistoryRepositoryAdapter;
    private final ResourceHistoryRepositoryAdapter resourceHistoryRepositoryAdapter;
    private final ResultManager resultManager;
    private final InstantFactory instantFactory;
    private final RbacService rbacService;

    @Override
    public Flux<SearchHistory> findSearchHistoryForUser(Tenant tenant) {
        return getUser()
                .flatMapMany(user ->
                        this.searchHistoryRepositoryAdapter.findHistoryForUser(tenant, user));
    }

    @Override
    public Flux<SearchHistory> addSearchHistoryForUser(Tenant tenant, SearchHistory history) {
        Instant now = this.instantFactory.now();
        history.setCreated(now);
        history.setId(UUID.randomUUID().toString());
        return getUser()
                .flatMapMany(user -> this.searchHistoryRepositoryAdapter.addHistoryForUser(tenant, history, user)
                        .thenMany(this.searchHistoryRepositoryAdapter.findHistoryForUser(tenant, user)))
                ;
    }

    @Override
    public Flux<Result> findResourceHistoryForUser(Tenant tenant) {
        return getUser()
                .flatMapMany(user -> this.resourceHistoryRepositoryAdapter.findHistoryForUser(tenant, user)
                        // Audit du 2026-10-25 : la règle de la recherche globale (ADR 0043) — relue sous le droit
                        // de lecture de son type, rendue en résumé ; refusée ou d'un type non filtré, RETIRÉE.
                        .concatMap(r -> this.resultManager.enrich(tenant, r.getResourceId(), r.getResourceType()))
                        .concatMap(hit -> this.rbacService.hasAnyPermissions(tenant, SearchManager.readScopes(hit))
                                .filter(Boolean::booleanValue)
                                .map(readable -> new Result(hit.type(), hit.summary()))));
    }

    @Override
    public Mono<Void> addResourceHistoryForUser(Tenant tenant, ResourceHistory history) {
        if (!ResultManager.TYPES.contains(history.getResourceType())) {
            return Mono.error(graal.systems.core.SharedErrorCodes.WRONG_TYPE_PARAMETER.wrapAsException("type",
                    "one of " + String.join(", ", ResultManager.TYPES), history.getResourceType()));
        }
        Instant now = this.instantFactory.now();
        history.setCreated(now);
        history.setId(UUID.randomUUID().toString());
        return getUser()
                .flatMap(user -> this.resourceHistoryRepositoryAdapter.addHistoryForUser(tenant, history, user));
    }

    /**
     * L'historique est celui d'un UTILISATEUR. Un jeton CLIENT n'en a pas : vide, et rien n'est écrit. Avant
     * (2026-10-30), {@code .map(a -> a.getUser())} rendait {@code null} pour lui : « The mapper returned a
     * null value », 500 — même défaut que la création d'une expérience par un jeton machine.
     */
    private Mono<User> getUser() {
        return ReactiveSecurityContextHolder.getContext()
                .map(SecurityContext::getAuthentication)
                .filter(InternalAuthentication.class::isInstance)
                .mapNotNull(a -> ((InternalAuthentication) a).getUser());
    }
}
