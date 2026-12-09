// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.adapter;

import graal.systems.core.Tenant;
import graal.systems.system.Workflow;
import graal.systems.system.WorkflowRevision;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;

/** The saved definitions of the workflows (ADR 0102 §6). */
public interface WorkflowRevisionRepositoryAdapter {

    /** Records the definition as a new revision when it differs from the last one ; nothing otherwise. */
    Mono<Void> record(Tenant tenant, Workflow workflow, String author, Instant now);

    /** The revisions, newest first, without their definition. */
    Flux<WorkflowRevision> findRevisions(Tenant tenant, String workflowId);

    /** One revision with its definition. */
    Mono<WorkflowRevision> findRevision(Tenant tenant, String workflowId, int revision);
}
