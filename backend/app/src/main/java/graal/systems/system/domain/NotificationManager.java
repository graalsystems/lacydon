package graal.systems.system.domain;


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
import graal.systems.system.port.NotificationManagerInputPort;
import graal.systems.core.FeatureDisabledException;
import graal.systems.core.Tenant;
import graal.systems.system.domain.notifications.NotificationDeliveries;
import graal.systems.core.metrics.GraalObservations;
import io.micrometer.common.KeyValues;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.observation.ObservationRegistry;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;

import java.util.List;

@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__({@Autowired, @Lazy}))
public class NotificationManager implements NotificationManagerInputPort {

    private final List<NotificationProcessor> processors;
    private final graal.systems.system.domain.notifications.NotificationDeliveryHistory deliveries;

    @Override
    public reactor.core.publisher.Flux<NotificationDelivery> findDeliveries(Tenant tenant, String kind, String sourceId) {
        return this.deliveries.find(tenant.getId(), kind, sourceId);
    }

    @Override
    public void onStart(List<Notification> notifications, Tenant tenant, Job job, JobRun jobRun) {
        on("start", (processor, notification) -> {
            processor.onStart(notification, tenant, job, jobRun);
        }, notifications);
    }

    @Override
    public void onStart(List<Notification> notifications, Tenant tenant, Workflow workflow, WorkflowRun workflowRun) {
        on("start", (processor, notification) -> {
            processor.onStart(notification, tenant, workflow, workflowRun);
        }, notifications);
    }

    @Override
    public void onSuccess(List<Notification> notifications, Tenant tenant, Job job, JobRun jobRun) {
        on("success", (processor, notification) -> {
            processor.onSuccess(notification, tenant, job, jobRun);
        }, notifications);
    }

    @Override
    public void onSuccess(List<Notification> notifications, Tenant tenant, Workflow workflow, WorkflowRun workflowRun) {
        on("success", (processor, notification) -> {
            processor.onSuccess(notification, tenant, workflow, workflowRun);
        }, notifications);
    }

    @Override
    public void onFailure(List<Notification> notifications, Tenant tenant, Job job, JobRun jobRun) {
        on("failure", (processor, notification) -> {
            processor.onFailure(notification, tenant, job, jobRun);
        }, notifications);
    }

    @Override
    public void onFailure(List<Notification> notifications, Tenant tenant, Workflow workflow, WorkflowRun workflowRun) {
        on("failure", (processor, notification) -> {
            processor.onFailure(notification, tenant, workflow, workflowRun);
        }, notifications);
    }

    @Override
    public void onAlert(List<Notification> notifications, Tenant tenant, java.util.Map<String, Object> payload) {
        on("alert", (processor, notification) -> processor.onAlert(notification, tenant, payload), notifications);
    }

    /**
     * {@code graal.notifications.deliveries} pour ce qu'aucun processeur ne sert ({@code unsupported}) ou
     * qui lève ({@code failed}) ; l'issue d'un envoi est comptée par son processeur. Facultatif (tests).
     */
    private NotificationDeliveries metrics = new NotificationDeliveries(null);

    @Autowired(required = false)
    public void setMeterRegistry(MeterRegistry meterRegistry) {
        this.metrics = new NotificationDeliveries(meterRegistry);
    }

    /** Le span {@code graal.trace.notification.send} de chaque alerte ; facultatif. */
    private ObservationRegistry observationRegistry = ObservationRegistry.NOOP;

    @Autowired(required = false)
    public void setObservationRegistry(ObservationRegistry observationRegistry) {
        this.observationRegistry = observationRegistry;
    }

    /** {@code event} : {@code start}, {@code success} ou {@code failure}, le tag de la métrique. */
    public void on(String event, OnCallback callback, List<Notification> notifications) {
       if (notifications == null) {
            return; // un job qui n'a que onSuccess : un échec ne lève plus de NPE
        }
        for (Notification notification : notifications) {
            boolean served = false;
            for (NotificationProcessor processor : this.processors) {
                if (processor.getSupportedNotificationTypes().contains(notification.getClass())) {
                    served = true;
                    try {
                        // Un span par envoi : canal et événement (bornés) ; jamais la destination.
                        GraalObservations.observe(this.observationRegistry, GraalObservations.NOTIFICATION_SEND, "notification send",
                                KeyValues.of(GraalObservations.kv("channel", NotificationDeliveries.channel(notification)),
                                        GraalObservations.kv("event", event)),
                                KeyValues.empty(), () -> callback.doOn(processor, notification));
                    } catch (Exception e) {
                        log.error("Can not process notification {}", notification, e);
                        this.metrics.record(NotificationDeliveries.channel(notification), event,
                                e instanceof FeatureDisabledException ? NotificationDeliveries.UNSUPPORTED : NotificationDeliveries.FAILED);
                    }
                }
            }
            if (!served) {
                this.metrics.record(NotificationDeliveries.channel(notification), event, NotificationDeliveries.UNSUPPORTED);
            }
        }
    }

    public interface OnCallback {
        void doOn(NotificationProcessor processor, Notification notification);
    }
}
