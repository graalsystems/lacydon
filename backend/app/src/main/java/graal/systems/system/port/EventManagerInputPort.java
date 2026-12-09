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

import graal.systems.system.*;
import graal.systems.core.Tenant;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

public interface EventManagerInputPort {

    Flux<Event> findJobRunEventsForObjectTypeAndId(Tenant tenant, Job j, JobRun r, String objectType, String objectId);

    Flux<Event> findWorkflowRunEventsForObjectTypeAndId(Tenant tenant, Workflow j, WorkflowRun r, String objectType, String objectId);

    Mono<Event> createEventForObjectTypeAndId(Tenant tenant, Event event);
}
