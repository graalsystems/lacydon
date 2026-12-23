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
import graal.systems.system.ConnectionTestResult;
import graal.systems.system.DataConnection;
import graal.systems.system.Project;
import reactor.core.publisher.Mono;

/**
 * The test of an {@code http} connection by an ephemeral run in {@code graal-run} (ADR 0071, addendum of
 * 2026-11-04; {@link graal.systems.system.ConnectionTestRuns}), and since lot K4 of ADR 0114 (2026-11-25) that
 * of ANY Kerberized connection. Called by {@code DataConnectionManager} AFTER the permission ({@code
 * /project/edit}), the
 * destination guard ({@code http}) and the opening of the secret.
 */
public interface ConnectionTestRunInputPort {

    /** True if the test of an {@code http} connection goes through a run ({@code graal.connections.test-in-run.enabled}). */
    boolean enabled();

    /**
     * Starts the test run and waits for its result, at most the configured delay. {@code secret} is the OPENED
     * value of the
     * bound secret, or {@code null}: it only goes into the run's Secret.
     */
    Mono<ConnectionTestResult> test(Tenant tenant, Project project, DataConnection connection, String secret);

    /**
     * The same, on the infrastructure {@code infrastructureId} when the caller names it ({@code infrastructure_id}
     * of
     * {@code POST …/test}, ADR 0114 lot K4: the one from which its runs reach the KDC and the service), read under
     * THEIR
     * permission ({@code /infrastructure/read}, ordinary path of a run); {@code null}: the configured choice.
     */
    default Mono<ConnectionTestResult> test(Tenant tenant, Project project, DataConnection connection, String secret, String infrastructureId) {
        return test(tenant, project, connection, secret);
    }
}
