package graal.systems.system.adapter;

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

import graal.systems.system.Workspace;
import graal.systems.core.Tenant;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;

public interface WorkspaceRepositoryAdapter {

    Mono<Page<Workspace>> findWorkspaces(Tenant tenant, Pageable pageable);

    Mono<Workspace> findWorkspaceById(Tenant tenant, String id);

    Mono<Workspace> updateWorkspace(Tenant tenant, Workspace workspace);

    Mono<Workspace> createWorkspace(Tenant tenant, Workspace workspace);

    Mono<Void> deleteWorkspace(Tenant tenant, Workspace workspace);

    Flux<Workspace> findAllWorkspaces(Tenant tenant);

    /**
     * Note l'état VOULU d'un espace (SEC-12, 2026-10-06) : arrêté par {@code POST /workspaces/{id}/stop},
     * repris par {@code /start}. Colonne hors contrat, jamais écrite par un PATCH : un espace ne
     * sort pas des quotas en se déclarant arrêté.
     */
    Mono<Void> markWorkspaceStopped(Tenant tenant, String workspaceId, boolean stopped);

    /**
     * F8.12 (2026-10-10) : l'espace se met EN MARCHE à {@code at} (création, {@code /start}) — début de la
     * période que facturera son prochain arrêt ou sa suppression.
     */
    Mono<Void> markWorkspaceStarted(Tenant tenant, String workspaceId, Instant at);

    /**
     * F8.12 : le début de la période de marche COURANTE ({@code started}, à défaut la création), vide si
     * l'espace est arrêté (sa période a déjà été facturée) ou absent.
     */
    Mono<Instant> findRunningSince(Tenant tenant, String workspaceId);

    /** Les espaces du locataire sur une infrastructure qui ne sont pas arrêtés : ils réservent leur instance. */
    Flux<Workspace> findRunningWorkspacesOnInfrastructures(Tenant tenant);

    /**
     * Note la dernière activité de l'espace (dette 58, arrêt sur inactivité) : n'avance jamais l'heure
     * en arrière. Sans effet sur un espace absent — c'est une trace, pas une écriture désignée.
     */
    Mono<Void> touchWorkspace(String tenantId, String workspaceId, Instant at);

    /**
     * Les espaces de TOUS les locataires inactifs depuis {@code before} : dernière activité notée, à
     * défaut la création, antérieure à {@code before}. Aucun filtre sur l'état du pod, que la base ne
     * connaît pas.
     */
    Flux<IdleWorkspace> findIdleWorkspaces(Instant before);

    /** Un espace inactif et son locataire (la table porte {@code tenant_id}, l'objet {@link Workspace} non). */
    record IdleWorkspace(String tenantId, Workspace workspace) {
    }
}
