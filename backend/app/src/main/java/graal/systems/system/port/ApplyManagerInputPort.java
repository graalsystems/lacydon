package graal.systems.system.port;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.system.DataConnection;
import graal.systems.system.Job;
import graal.systems.system.Project;
import graal.systems.system.Workflow;
import reactor.core.publisher.Mono;

/**
 * L'« apply » par nom (lot L6, 2026-10-21) : {@code PUT} idempotent d'un job, d'un workflow ou d'une connexion
 * d'un projet, adressé par son NOM (le fichier versionné dans git ne connaît pas l'identifiant). Absent : créé ;
 * présent : mis à jour. Tout passe par les managers de création et de mise à jour : mêmes validations, mêmes droits.
 */
public interface ApplyManagerInputPort {

    /** Le résultat et s'il a été créé (201) ou mis à jour (200). */
    record Applied<T>(T value, boolean created) {
    }

    Mono<Applied<Job>> applyJob(Tenant tenant, Project project, String name, Mono<Job> body);

    Mono<Applied<Workflow>> applyWorkflow(Tenant tenant, Project project, String name, Mono<Workflow> body);

    Mono<Applied<DataConnection>> applyConnection(Tenant tenant, Project project, String name, Mono<DataConnection> body);
}
