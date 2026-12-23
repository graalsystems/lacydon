// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.domain.notifications;

import graal.systems.core.date.InstantFactory;
import graal.systems.system.NotificationDelivery;
import graal.systems.system.adapter.NotificationDeliveryRepositoryAdapter;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.Map;
import java.util.UUID;

/**
 * The send history of alerts (2026-10-19) and its metric.
 *
 * <p><b>Metric.</b> It is no longer counted here but by the processors, at the source
 * ({@link NotificationDeliveries}, {@code GraalMeter.NOTIFICATIONS_DELIVERIES}): an alert without a job or
 * workflow, an unserved channel or one without SMTP ({@code unsupported}) have no history row.
 *
 * <p><b>Retention.</b> Enforced on write: sends older than
 * {@code graal.notifications.deliveries.retention} (30 days) and, per job or workflow, beyond the
 * {@code graal.notifications.deliveries.max-per-source} (200) most recent are deleted.
 *
 * <p>A failure to write the history never makes the send fail: it is logged.
 */
@Slf4j
@Service
public class NotificationDeliveryHistory {

    /** A page of history: the console only shows the latest ones. */
    static final int READ_LIMIT = 50;

    private final NotificationDeliveryRepositoryAdapter repository;
    private final InstantFactory instantFactory;
    private final Duration retention;
    private final int maxPerSource;

    @Autowired
    public NotificationDeliveryHistory(@Lazy NotificationDeliveryRepositoryAdapter repository, InstantFactory instantFactory,
                                  @Value("${graal.notifications.deliveries.retention:P30D}") Duration retention,
                                  @Value("${graal.notifications.deliveries.max-per-source:200}") int maxPerSource) {
        this.repository = repository;
        this.instantFactory = instantFactory;
        this.retention = retention;
        this.maxPerSource = Math.max(1, maxPerSource);
    }

    /**
     * The skeleton of a send, drawn from the alert ({@link AlertPayload}): the source (job or workflow),
     * the run and the event. {@code null} if the alert does not name its source.
     */
    public static NotificationDelivery of(Map<String, Object> payload, String type, String notificationId) {
        Object job = payload.get("job_id");
        Object workflow = payload.get("workflow_id");
        if (job == null && workflow == null) {
            return null;
        }
        NotificationDelivery d = new NotificationDelivery();
        d.setId(UUID.randomUUID().toString());
        d.setSourceKind(job != null ? NotificationSecrets.JOB : NotificationSecrets.WORKFLOW);
        d.setSourceId(String.valueOf(job != null ? job : workflow));
        d.setRunId(payload.get("run_id") == null ? null : String.valueOf(payload.get("run_id")));
        d.setNotificationId(notificationId);
        d.setType(type);
        d.setEvent(String.valueOf(payload.getOrDefault("event", "unknown")));
        d.setAttempts(1);
        return d;
    }

    /** Counts the send, then writes it (never fails). */
    public Mono<Void> record(String tenantId, NotificationDelivery delivery) {
        if (delivery == null) {
            return Mono.empty();
        }
        if (StringUtils.isBlank(tenantId)) {
            return Mono.empty();
        }
        if (delivery.getCreated() == null) {
            delivery.setCreated(this.instantFactory.now());
        }
        delivery.setError(StringUtils.abbreviate(delivery.getError(), 512));
        delivery.setDestination(StringUtils.abbreviate(delivery.getDestination(), 512));
        return Mono.defer(() -> this.repository.record(tenantId, delivery, delivery.getCreated().minus(this.retention), this.maxPerSource))
                .onErrorResume(e -> {
                    log.error("Alert delivery {} not written to the history: {}", delivery.getEvent(), e.getMessage());
                    return Mono.empty();
                });
    }

    /** The latest sends of a job or a workflow, most recent first. The PERMISSION is checked by the caller. */
    public Flux<NotificationDelivery> find(String tenantId, String kind, String sourceId) {
        return this.repository.findBySource(tenantId, kind, sourceId, READ_LIMIT);
    }
}
