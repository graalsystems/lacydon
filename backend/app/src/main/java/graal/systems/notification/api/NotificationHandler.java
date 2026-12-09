package graal.systems.notification.api;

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

import graal.systems.core.AuthenticationType;
import graal.systems.core.InternalAuthentication;
import graal.systems.core.SharedErrorCodes;
import graal.systems.notification.Notification;
import graal.systems.notification.port.NotificationManagerInputPort;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;

@Slf4j
@Component
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class NotificationHandler {

    private final TenantWebArgumentResolver tenantWebArgumentResolver;
    private final NotificationManagerInputPort notificationManagerInputPort;

    public Mono<ServerResponse> send(ServerRequest request) {
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        request.bodyToMono(Notification.class)
                                // Mono<Void> : `then`, pas `flatMap` — un Mono<Void> n'émet rien, le flatMap ne
                                // s'exécutait jamais : notification rangée, 200 sans corps au lieu de 201 (2026-10-25).
                                // `then` DANS le flatMap : un corps absent reste sans réponse, comme avant.
                                .flatMap(notification -> this.notificationManagerInputPort.sendNotification(tenant, notification)
                                        .then(ServerResponse.status(HttpStatus.CREATED).build()))
                );
    }

    public Mono<ServerResponse> findNotifications(ServerRequest request) {
        return ReactiveSecurityContextHolder.getContext()
                .map(SecurityContext::getAuthentication)
                .flatMap(a -> {
                    InternalAuthentication authentication = (InternalAuthentication) a;

                    if (AuthenticationType.USER.equals(authentication.getType())) {
                        return this.tenantWebArgumentResolver.getTenant(request)
                                .flatMap(tenant ->
                                        this.notificationManagerInputPort.findNotificationsByUser(tenant, authentication.getUser().getId())
                                                .collectList()
                                                .flatMap(m -> ServerResponse.ok()
                                                        .contentType(Constants.DATA_NOTIFICATION)
                                                        .bodyValue(m)));
                    }
                    return Mono.error(SharedErrorCodes.G_UNAUTHORIZED.wrapAsException());
                });
    }
    
}
