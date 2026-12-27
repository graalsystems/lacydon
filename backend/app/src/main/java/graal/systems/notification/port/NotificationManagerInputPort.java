package graal.systems.notification.port;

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
import graal.systems.notification.Notification;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

public interface NotificationManagerInputPort {

    /**
     * The number of notifications kept per recipient, hence the most a read can ask for. Those the platform wrote and
     * those people and applications sent are counted apart: the second never push out the first.
     */
    int INBOX_DEPTH = 100;

    /**
     * Of those sent through the API, how many one sender keeps in one inbox: it neither pushes out the others' nor
     * fills what a read returns by default.
     */
    int SENDER_DEPTH = 10;

    /** What a read returns when it does not say how many. */
    int DEFAULT_SIZE = 20;

    Mono<Void> sendNotification(Tenant tenant, Notification notification);

    Flux<Notification> streamNotificationsByUser(Tenant tenant, String userId);

    Flux<Notification> findNotificationsByUser(Tenant tenant, String userId, int size);
}
