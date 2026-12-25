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
import graal.systems.system.Trigger;
import graal.systems.system.Project;
import graal.systems.system.Workflow;
import reactor.core.publisher.Mono;

/**
 * "Apply" by name (lot L6, 2026-10-21): idempotent {@code PUT} of a job, workflow, connection or trigger
 * of a project, addressed by its NAME (the file versioned in git does not know the identifier). Absent: created;
 * present: updated. Everything goes through the creation and update managers: same validations, same
 * permissions.
 */
public interface ApplyManagerInputPort {

    /** The result and whether it was created (201) or updated (200). */
    record Applied<T>(T value, boolean created) {
    }

    Mono<Applied<Job>> applyJob(Tenant tenant, Project project, String name, Mono<Job> body);

    Mono<Applied<Workflow>> applyWorkflow(Tenant tenant, Project project, String name, Mono<Workflow> body);

    Mono<Applied<DataConnection>> applyConnection(Tenant tenant, Project project, String name, Mono<DataConnection> body);

    /** A created webhook trigger carries its signing secret, returned this once, as at its creation. */
    Mono<Applied<Trigger>> applyTrigger(Tenant tenant, Project project, String name, Mono<Trigger> body);
}
