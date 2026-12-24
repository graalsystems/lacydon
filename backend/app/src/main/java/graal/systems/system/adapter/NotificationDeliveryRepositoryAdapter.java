// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.adapter;

import graal.systems.system.NotificationDelivery;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.Collection;

/**
 * The alerts of a job or a workflow in the database (2026-10-19): the delivery history
 * ({@code s_system.notification_delivery}) and the SEALED secret of each webhook
 * ({@code s_system.notification_secret}). Sealing is the domain's business (tenant vault).
 */
public interface NotificationDeliveryRepositoryAdapter {

    /**
     * Writes a delivery, then bounds the history of its source: rows older than {@code before}
     * and those beyond the {@code keep} most recent are deleted, in the same statement.
     */
    Mono<Void> record(String tenantId, NotificationDelivery delivery, Instant before, int keep);

    /** The deliveries of a source, from newest to oldest. */
    Flux<NotificationDelivery> findBySource(String tenantId, String sourceKind, String sourceId, int limit);

    Mono<Void> saveSecret(String tenantId, String sourceKind, String sourceId, String notificationId, String sealed, Instant created);

    /** The sealed secret of a notification, if it exists. */
    Mono<String> sealedSecret(String tenantId, String notificationId);

    /** Removes the secrets of a source that are no longer in {@code kept} (notification removed). */
    Mono<Void> forgetSecretsExcept(String tenantId, String sourceKind, String sourceId, Collection<String> kept);

    /** The known notification ids of a source. */
    Flux<String> secretIds(String tenantId, String sourceKind, String sourceId);
}
