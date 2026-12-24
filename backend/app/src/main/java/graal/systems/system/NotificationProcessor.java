package graal.systems.system;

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

import graal.systems.core.Tenant;

import java.util.List;


public interface NotificationProcessor {

    List<Class> getSupportedNotificationTypes();

    void onStart(Notification notification, Tenant tenant, Job job, JobRun jobRun);

    void onStart(Notification notification, Tenant tenant, Workflow workflow, WorkflowRun workflowRun);

    void onSuccess(Notification notification, Tenant tenant, Job job, JobRun jobRun);

    void onSuccess(Notification notification, Tenant tenant, Workflow workflow, WorkflowRun workflowRun);

    void onFailure(Notification notification, Tenant tenant, Job job, JobRun jobRun);

    void onFailure(Notification notification, Tenant tenant, Workflow workflow, WorkflowRun workflowRun);

    /**
     * An SLA alert (lot L5, 2026-10-21): delay, slowness, failure, recovery. {@code payload} is that of
     * {@code AlertPayload.sla}. By default, nothing: a channel that cannot send it ignores it.
     */
    default void onAlert(Notification notification, Tenant tenant, java.util.Map<String, Object> payload) {
    }
}
