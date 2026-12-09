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

/**
 * La recherche globale, filtrée par le droit de lecture de CHAQUE résultat (ADR 0043, conditions de
 * l'ADR 0026).
 *
 * <ol>
 *   <li>Le dépôt rend au plus {@value #CANDIDATES} candidats du locataire, lus dans les tables
 *       sources ;</li>
 *   <li>chacun est relu sous le droit de lecture de son type, avec les scopes des routes qui le lisent
 *       ({@link #readScopes}) ; un résultat refusé est RETIRÉ, jamais masqué ni rendu vide ;</li>
 *   <li>au plus {@value #MAX_RESULTS} résultats sont rendus, dans l'ordre de pertinence.</li>
 * </ol>
 *
 * <p>Un type inconnu du filtre n'a aucun scope : personne ne le lit
 * ({@code hasAnyPermissions} d'une liste vide est faux).</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__({@Autowired, @Lazy}))
public class SearchManager implements SearchManagerInputPort {

    /** Candidats lus en base avant le filtre de droit. */
    static final int CANDIDATES = 200;
    /** Résultats rendus au plus. */
    static final int MAX_RESULTS = 50;
    /** Longueur maximale du terme cherché. */
    static final int MAX_QUERY_LENGTH = 200;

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
        return this.searchOperationAdapter.findByQuery(tenant, query, CANDIDATES)
                // concatMap : l'ordre de pertinence du dépôt est gardé
                .concatMap(hit -> this.rbacService.hasAnyPermissions(tenant, readScopes(hit))
                        .filter(Boolean::booleanValue)
                        .map(readable -> new Result(hit.type(), hit.summary())))
                .take(MAX_RESULTS);
    }

    /** L'index n'existe plus (ADR 0043) : rien à reconstruire. */
    @Override
    public Mono<Void> indexAll(Tenant tenant) {
        return this.searchOperationAdapter.indexAll(tenant);
    }

    /**
     * Les scopes qui donnent la LECTURE d'un résultat : ceux de la route {@code GET} de son type.
     * <ul>
     *   <li>projet : {@code /project/read} sur lui ;</li>
     *   <li>job : {@code /project/read} sur son projet, ou {@code /job/read} sur lui
     *       ({@code JobManager.findJobByJobId}) ;</li>
     *   <li>workflow : {@code /workflow/read} sur lui ({@code WorkflowManager.findWorkflowById}) ;</li>
     *   <li>infrastructure : {@code /infrastructure/read} sur elle ;</li>
     *   <li>endpoint : {@code /endpoint/read} sur son projet ou sur lui ;</li>
     *   <li>catalogue, base, table : {@code /catalog/read} sur le catalogue (une base ou une table n'a
     *       pas d'affectation propre).</li>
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
                if (hit.layerId() != null) {
                    scopes.add(Scope.of(CommonActions.CATALOG, hit.layerId(), CommonActions.CATALOG_READ));
                }
            }
            default -> {
                // aucun scope : personne ne lit
            }
        }
        return scopes;
    }
}
