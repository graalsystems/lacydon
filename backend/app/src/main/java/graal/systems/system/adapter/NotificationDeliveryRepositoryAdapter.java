// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.adapter;

import graal.systems.system.NotificationDelivery;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.Collection;

/**
 * Les alertes d'un job ou d'un workflow en base (2026-10-19) : l'historique d'envoi
 * ({@code s_system.notification_delivery}) et le secret SCELLÉ de chaque webhook
 * ({@code s_system.notification_secret}). Le scellement est l'affaire du domaine (coffre du locataire).
 */
public interface NotificationDeliveryRepositoryAdapter {

    /**
     * Écrit un envoi, puis borne l'historique de sa source : les lignes antérieures à {@code before}
     * et celles au-delà des {@code keep} plus récentes sont supprimées, dans la même instruction.
     */
    Mono<Void> record(String tenantId, NotificationDelivery delivery, Instant before, int keep);

    /** Les envois d'une source, du plus récent au plus ancien. */
    Flux<NotificationDelivery> findBySource(String tenantId, String sourceKind, String sourceId, int limit);

    Mono<Void> saveSecret(String tenantId, String sourceKind, String sourceId, String notificationId, String sealed, Instant created);

    /** Le secret scellé d'une notification, s'il existe. */
    Mono<String> sealedSecret(String tenantId, String notificationId);

    /** Retire les secrets d'une source qui ne sont plus dans {@code kept} (notification retirée). */
    Mono<Void> forgetSecretsExcept(String tenantId, String sourceKind, String sourceId, Collection<String> kept);

    /** Les identifiants de notification connus d'une source. */
    Flux<String> secretIds(String tenantId, String sourceKind, String sourceId);
}
