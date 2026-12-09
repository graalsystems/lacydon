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
import graal.systems.system.ConnectionInspectRequest;
import graal.systems.system.ConnectionInspection;
import graal.systems.system.ConnectionTestResult;
import graal.systems.system.DataConnection;
import graal.systems.system.Project;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.function.Function;

/**
 * Les connexions de données d'un projet (lot L07). Droits : LIRE = {@code /project/read} sur le
 * projet, ÉCRIRE, TESTER, INSPECTER = {@code /project/edit} (tester ou inspecter ouvre le secret).
 * Les corps sont lus APRÈS le contrôle de droit ({@code RightBeforeValidationTest}) : ils arrivent en
 * {@code Mono}.
 */
public interface DataConnectionManagerInputPort {

    Flux<DataConnection> findConnections(Tenant tenant, Project project);

    Mono<DataConnection> findConnectionById(Tenant tenant, Project project, String id);

    Mono<DataConnection> createConnection(Tenant tenant, Project project, Mono<DataConnection> body);

    Mono<DataConnection> updateConnection(Tenant tenant, Project project, String id, Function<DataConnection, Mono<DataConnection>> patch);

    Mono<DataConnection> deleteConnection(Tenant tenant, Project project, String id);

    default Mono<ConnectionTestResult> testConnection(Tenant tenant, Project project, String id) {
        return testConnection(tenant, project, id, null);
    }

    /**
     * Le test, sur l'infrastructure {@code infrastructureId} quand l'appelant la nomme (paramètre {@code infrastructure_id},
     * pour un test qui passe par un run : {@code http} sous {@code test-in-run}, toute connexion kerbérisée depuis le lot
     * K4 de l'ADR 0114) ; {@code null} : le choix réglé.
     */
    Mono<ConnectionTestResult> testConnection(Tenant tenant, Project project, String id, String infrastructureId);

    Mono<ConnectionInspection> inspectConnection(Tenant tenant, Project project, String id, Mono<ConnectionInspectRequest> body);

    /** Les connexions d'un projet, sans contrôle de droit : pour l'ordonnanceur (egress d'un run). */
    Flux<DataConnection> internalFindConnections(Tenant tenant, String projectId);

    /** Plateforme seule (pont du catalogue) : les connexions publiées au catalogue du locataire (ADR 0106, lot H2b). */
    Flux<DataConnection> internalPublishedConnections(Tenant tenant);

    /**
     * Plateforme seule (pont du catalogue) : les tables d'une connexion publiée, au plus {@code max} (une de plus
     * signale une liste tronquée). La connexion est relue : dépubliée ou supprimée entre-temps, rien n'est rendu.
     */
    Mono<java.util.List<graal.systems.core.catalog.EngineTable>> internalHarvest(Tenant tenant, String projectId, String connectionId, int max);
    /**
     * ADR 0102 : a connection of the project and its secret, opened for a workflow step under the system identity —
     * the launcher's right to use it was checked when the run was accepted. The secret is still checked to be bound
     * to the project and to the destination. 404 {@code CONNECTION_NOT_FOUND} when absent.
     */
    Mono<graal.systems.system.OpenedConnection> openConnection(Tenant tenant, String projectId, String id);
}
