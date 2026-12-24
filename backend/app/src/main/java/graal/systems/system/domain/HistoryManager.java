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
                        // Audit of 2026-10-25: the rule of the global search (ADR 0043) — read back under the read
                        // permission of its type, returned as a summary; refused or of an unfiltered type, REMOVED.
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
     * The history is that of a USER. A CLIENT token has none: empty, and nothing is written. Before
     * (2026-10-30), {@code .map(a -> a.getUser())} returned {@code null} for it: "The mapper returned a
     * null value", 500 — same defect as the creation of an experiment by a machine token.
     */
    private Mono<User> getUser() {
        return ReactiveSecurityContextHolder.getContext()
                .map(SecurityContext::getAuthentication)
                .filter(InternalAuthentication.class::isInstance)
                .mapNotNull(a -> ((InternalAuthentication) a).getUser());
    }
}
