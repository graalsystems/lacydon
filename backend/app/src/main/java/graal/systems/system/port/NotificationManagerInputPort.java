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
     * Les derniers envois d'alertes d'un job ou d'un workflow ({@code kind} = {@code job} ou
     * {@code workflow}), du plus récent au plus ancien (2026-10-19). Le droit de LIRE la source est
     * vérifié par l'appelant, qui l'a relue sous ce droit.
     */
    Flux<NotificationDelivery> findDeliveries(Tenant tenant, String kind, String sourceId);

    void onStart(List<Notification> notifications, Tenant tenant, Job job, JobRun jobRun);

    void onStart(List<Notification> notifications, Tenant tenant, Workflow workflow, WorkflowRun workflowRun);

    void onSuccess(List<Notification> notifications, Tenant tenant, Job job, JobRun jobRun);

    void onSuccess(List<Notification> notifications, Tenant tenant, Workflow workflow, WorkflowRun workflowRun);

    void onFailure(List<Notification> notifications, Tenant tenant, Job job, JobRun jobRun);

    void onFailure(List<Notification> notifications, Tenant tenant, Workflow workflow, WorkflowRun workflowRun);

    /** Alerte de SLA (lot L5, 2026-10-21) : {@code payload} vient de {@code AlertPayload.sla}. */
    void onAlert(List<Notification> notifications, Tenant tenant, java.util.Map<String, Object> payload);
}
