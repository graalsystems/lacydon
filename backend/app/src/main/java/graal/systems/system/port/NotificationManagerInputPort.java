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

import java.util.List;

public interface NotificationManagerInputPort {

    /**
     * The latest alert sends of a job or a workflow ({@code kind} = {@code job} or
     * {@code workflow}), most recent first (2026-10-19). The permission to READ the source is
     * checked by the caller, which re-read it under that permission.
     */
    Flux<NotificationDelivery> findDeliveries(Tenant tenant, String kind, String sourceId);

    void onStart(List<Notification> notifications, Tenant tenant, Job job, JobRun jobRun);

    void onStart(List<Notification> notifications, Tenant tenant, Workflow workflow, WorkflowRun workflowRun);

    void onSuccess(List<Notification> notifications, Tenant tenant, Job job, JobRun jobRun);

    void onSuccess(List<Notification> notifications, Tenant tenant, Workflow workflow, WorkflowRun workflowRun);

    void onFailure(List<Notification> notifications, Tenant tenant, Job job, JobRun jobRun);

    void onFailure(List<Notification> notifications, Tenant tenant, Workflow workflow, WorkflowRun workflowRun);

    /** SLA alert (lot L5, 2026-10-21): {@code payload} comes from {@code AlertPayload.sla}. */
    void onAlert(List<Notification> notifications, Tenant tenant, java.util.Map<String, Object> payload);
}
