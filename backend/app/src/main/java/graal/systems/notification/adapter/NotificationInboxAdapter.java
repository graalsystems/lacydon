package graal.systems.notification.adapter;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.notification.Notification;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * La boîte de notifications, partagée par toutes les répliques (audit R3.6) : table
 * {@code s_notification.notification}.
 */
public interface NotificationInboxAdapter {

    /**
     * Range {@code notification} dans la boîte de son destinataire, n'y garde que les {@code keep}
     * plus récentes, et rend le numéro d'ordre attribué.
     */
    Mono<Long> append(String tenantId, Notification notification, int keep);

    /** Les {@code limit} plus récentes du destinataire, de la plus ancienne à la plus récente. */
    Flux<Notification> latest(String recipient, int limit);

    /** Une notification par son numéro d'ordre ; vide si elle a déjà été purgée. */
    Mono<Notification> find(long seq);
}
