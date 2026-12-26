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
 * The data connections of a project (lot L07). Permissions: READ = {@code /project/read} on the
 * project, WRITE, TEST, INSPECT = {@code /project/edit} (testing or inspecting opens the secret).
 * Bodies are read AFTER the permission check ({@code RightBeforeValidationTest}): they arrive as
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
     * The test, on the infrastructure {@code infrastructureId} when the caller names it ({@code infrastructure_id}
     * parameter,
     * for a test that goes through a run: {@code http} under {@code test-in-run}, any Kerberized connection since
     * lot
     * K4 of ADR 0114); {@code null}: the configured choice.
     */
    Mono<ConnectionTestResult> testConnection(Tenant tenant, Project project, String id, String infrastructureId);

    Mono<ConnectionInspection> inspectConnection(Tenant tenant, Project project, String id, Mono<ConnectionInspectRequest> body);

    /** The connections of a project, without permission check: for the scheduler (egress of a run). */
    Flux<DataConnection> internalFindConnections(Tenant tenant, String projectId);

    /** Platform only (catalog bridge): the connections published to the tenant's catalog (ADR 0106, lot H2b). */
    Flux<DataConnection> internalPublishedConnections(Tenant tenant);

    /**
     * Platform only (catalog bridge): the tables of a published connection, at most {@code max} (one more
     * signals a truncated list). The connection is re-read: unpublished or deleted in the meantime, nothing is
     * returned.
     */
    Mono<java.util.List<graal.systems.core.catalog.EngineTable>> internalHarvest(Tenant tenant, String projectId, String connectionId, int max);
    /**
     * ADR 0102 : a connection of the project and its secret, opened for a workflow step under the system identity —
     * the launcher's right to use it was checked when the run was accepted. The secret is still checked to be bound
     * to the project and to the destination. 404 {@code CONNECTION_NOT_FOUND} when absent.
     */
    Mono<graal.systems.system.OpenedConnection> openConnection(Tenant tenant, String projectId, String id);

    /** The database kinds that the installed add-on modules declare (ADR 0140), with the presence of their driver. */
    Flux<graal.systems.system.ConnectionKind> findConnectionKinds();
}
