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

    Mono<Void> sendNotification(Tenant tenant, Notification notification);

    Flux<Notification> streamNotificationsByUser(Tenant tenant, String userId);

    Flux<Notification> findNotificationsByUser(Tenant tenant, String userId);
}
