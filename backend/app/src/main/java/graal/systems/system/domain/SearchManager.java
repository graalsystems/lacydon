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

import graal.systems.core.SharedErrorCodes;
import graal.systems.core.Tenant;
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.RbacService;
import graal.systems.security.rbac.Scope;
import graal.systems.system.Result;
import graal.systems.system.SearchHit;
import graal.systems.system.adapter.SearchOperationAdapter;
import graal.systems.system.port.SearchManagerInputPort;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * The global search, filtered by the read permission of EACH result (ADR 0043, conditions of
 * ADR 0026).
 *
 * <ol>
 *   <li>The repository returns at most {@value #CANDIDATES} candidates of the tenant, read from the source
 *       tables;</li>
 *   <li>catalog results (layer, database, table) are already filtered by the query, from the caller's
 *       {@code /catalog/read} (ADR 0131: the filter comes before the limit);</li>
 *   <li>every other result is read back under the read permission of its type, with the scopes of the routes
 *       that read it ({@link #readScopes}); a refused result is REMOVED, never masked or returned empty;</li>
 *   <li>at most {@value #MAX_RESULTS} results are returned, in order of relevance.</li>
 * </ol>
 *
 * <p>A type unknown to the filter has no scope: nobody reads it
 * ({@code hasAnyPermissions} of an empty list is false).</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__({@Autowired, @Lazy}))
public class SearchManager implements SearchManagerInputPort {

    /** Candidates read from the database before the permission filter. */
    static final int CANDIDATES = 200;
    /** Maximum results returned. */
    static final int MAX_RESULTS = 50;
    /** Maximum length of the searched term. */
    static final int MAX_QUERY_LENGTH = 200;

    private static final Set<String> CATALOG_TYPES = Set.of(SearchHit.CATALOG, SearchHit.DATABASE, SearchHit.TABLE);

    private final SearchOperationAdapter searchOperationAdapter;
    private final RbacService rbacService;

    @Override
    public Flux<Result> searchDocumentByQuery(Tenant tenant, Optional<String> input) {
        if (input.isEmpty() || input.get().isBlank()) {
            // Optional.get() nu → NoSuchElementException → 500 (2026-10-05)
            return Flux.error(SharedErrorCodes.MISSING_PARAMETER.wrapAsException("q"));
        }
        String query = input.get().trim();
        if (query.length() > MAX_QUERY_LENGTH) {
            return Flux.error(SharedErrorCodes.WRONG_TYPE_PARAMETER.wrapAsException("q",
                    "a text of at most " + MAX_QUERY_LENGTH + " characters", query.length() + " characters"));
        }
        return this.rbacService.grantedResources(tenant, CommonActions.CATALOG, CommonActions.CATALOG_READ)
                .flatMapMany(catalogRead -> this.searchOperationAdapter.findByQuery(tenant, query, CANDIDATES, catalogRead))
                // concatMap: the repository's order of relevance is kept
                .concatMap(hit -> (CATALOG_TYPES.contains(hit.type())
                        ? Mono.just(true)
                        : this.rbacService.hasAnyPermissions(tenant, readScopes(hit)))
                        .filter(Boolean::booleanValue)
                        .map(readable -> new Result(hit.type(), hit.summary())))
                .take(MAX_RESULTS);
    }

    /** The index no longer exists (ADR 0043): nothing to rebuild. */
    @Override
    public Mono<Void> indexAll(Tenant tenant) {
        return this.searchOperationAdapter.indexAll(tenant);
    }

    /**
     * The scopes that give READ access to a result: those of the {@code GET} route of its type.
     * <ul>
     *   <li>project: {@code /project/read} on it;</li>
     *   <li>job: {@code /project/read} on its project, or {@code /job/read} on it
     *       ({@code JobManager.findJobByJobId});</li>
     *   <li>workflow: {@code /workflow/read} on it ({@code WorkflowManager.findWorkflowById});</li>
     *   <li>infrastructure: {@code /infrastructure/read} on it;</li>
     *   <li>endpoint: {@code /endpoint/read} on its project or on it;</li>
     *   <li>catalog, database, table: {@code /catalog/read} on it or on an ancestor (ADR 0131).</li>
     * </ul>
     */
    static List<Scope> readScopes(SearchHit hit) {
        List<Scope> scopes = new ArrayList<>();
        switch (hit.type()) {
            case SearchHit.PROJECT -> scopes.add(Scope.of(CommonActions.PROJECT, hit.id(), CommonActions.PROJECT_READ));
            case SearchHit.JOB -> {
                if (hit.projectId() != null) {
                    scopes.add(Scope.of(CommonActions.PROJECT, hit.projectId(), CommonActions.PROJECT_READ));
                }
                scopes.add(Scope.of(CommonActions.JOB, hit.id(), CommonActions.JOB_READ));
            }
            case SearchHit.WORKFLOW -> scopes.add(Scope.of(CommonActions.WORKFLOW, hit.id(), CommonActions.WORKFLOW_READ));
            case SearchHit.INFRASTRUCTURE -> scopes.add(Scope.of(CommonActions.INFRASTRUCTURE, hit.id(), CommonActions.INFRASTRUCTURE_READ));
            case SearchHit.ENDPOINT -> {
                if (hit.projectId() != null) {
                    scopes.add(Scope.of(CommonActions.PROJECT, hit.projectId(), CommonActions.ENDPOINT_READ));
                }
                scopes.add(Scope.of(CommonActions.ENDPOINT, hit.id(), CommonActions.ENDPOINT_READ));
            }
            case SearchHit.CATALOG, SearchHit.DATABASE, SearchHit.TABLE -> {
                // no layer: nobody (a row the catalog cannot place)
                if (hit.layerId() != null) {
                    if (SearchHit.TABLE.equals(hit.type())) {
                        scopes.add(Scope.of(CommonActions.CATALOG, hit.id(), CommonActions.CATALOG_READ));
                    }
                    if (hit.databaseId() != null && !SearchHit.CATALOG.equals(hit.type())) {
                        scopes.add(Scope.of(CommonActions.CATALOG, hit.databaseId(), CommonActions.CATALOG_READ));
                    }
                    scopes.add(Scope.of(CommonActions.CATALOG, hit.layerId(), CommonActions.CATALOG_READ));
                }
            }
            default -> {
                // no scope: nobody reads
            }
        }
        return scopes;
    }
}
