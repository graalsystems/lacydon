package graal.systems.system.port;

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
import graal.systems.core.Blob;
import graal.systems.core.Tenant;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

public interface WorkspaceManagerInputPort {

    Mono<Page<Workspace>> findWorkspaces(Tenant tenant, Pageable pageable);

    Mono<Workspace> findWorkspaceById(Tenant tenant, String id);

    /** L'espace, sous le droit de LECTURE, sans interroger l'ordonnanceur (pas de statut) — sessions (ADR 0042 §5) et métriques d'usage (ADR 0053). */
    Mono<Workspace> readWorkspace(Tenant tenant, String id);

    /** L'espace à ouvrir : {@code /workspace/edit} exigé (ADR 0028). */
    Mono<Workspace> openWorkspace(Tenant tenant, String id);

    Mono<Workspace> createWorkspace(Tenant tenant, Workspace workspace);

    Mono<Workspace> deleteWorkspaceById(Tenant tenant, String id);

    Mono<Workspace> updateWorkspace(Tenant tenant, Workspace oldWorkspace, Workspace newWorkspace);

    Mono<Void> uploadFile(Tenant tenant, Workspace workspace, String path, Flux<Blob> data);

    /** Démarre l'espace (dette 58) : {@code /workspace/edit} sur l'espace, ou {@code /project/edit} sur son projet. */
    Mono<Workspace> startWorkspace(Tenant tenant, String id);

    /** Arrête l'espace (dette 58) : même droit que le démarrage. */
    Mono<Workspace> stopWorkspace(Tenant tenant, String id);
}
