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
 * The notification inbox, shared by all replicas (audit R3.6): table
 * {@code s_notification.notification}.
 */
public interface NotificationInboxAdapter {

    /**
     * Puts {@code notification} in its recipient's inbox, keeps only the {@code keep}
     * most recent there, and returns the sequence number assigned.
     */
    Mono<Long> append(String tenantId, Notification notification, int keep);

    /** The {@code limit} most recent of the recipient, from oldest to newest. */
    Flux<Notification> latest(String recipient, int limit);

    /** A notification by its sequence number; empty if it has already been purged. */
    Mono<Notification> find(long seq);
}
