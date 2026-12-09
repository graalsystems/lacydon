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
 * L'historique d'envoi des alertes (2026-10-19) et sa métrique.
 *
 * <p><b>Métrique.</b> Elle n'est plus comptée ici mais par les processeurs, à la source
 * ({@link NotificationDeliveries}, {@code GraalMeter.NOTIFICATIONS_DELIVERIES}) : une alerte sans job ni
 * workflow, un canal non servi ou sans SMTP ({@code unsupported}) n'ont pas de ligne d'historique.
 *
 * <p><b>Rétention.</b> Tenue à l'écriture : les envois de plus de
 * {@code graal.notifications.deliveries.retention} (30 jours) et, par job ou workflow, au-delà des
 * {@code graal.notifications.deliveries.max-per-source} (200) plus récents sont supprimés.
 *
 * <p>Un échec d'écriture de l'historique ne fait jamais échouer l'envoi : il est journalisé.
 */
@Slf4j
@Service
public class NotificationDeliveryHistory {

    /** Une page d'historique : la console n'en montre que les derniers. */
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
     * Le squelette d'un envoi, tiré de l'alerte ({@link AlertPayload}) : la source (job ou workflow),
     * le run et l'événement. {@code null} si l'alerte ne nomme pas sa source.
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

    /** Compte l'envoi, puis l'écrit (sans jamais échouer). */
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
                    log.error("Envoi d'alerte {} non écrit dans l'historique : {}", delivery.getEvent(), e.getMessage());
                    return Mono.empty();
                });
    }

    /** Les derniers envois d'un job ou d'un workflow, du plus récent au plus ancien. Le DROIT est vérifié par l'appelant. */
    public Flux<NotificationDelivery> find(String tenantId, String kind, String sourceId) {
        return this.repository.findBySource(tenantId, kind, sourceId, READ_LIMIT);
    }
}
