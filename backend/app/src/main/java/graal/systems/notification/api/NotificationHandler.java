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
import graal.systems.notification.StandardErrorCodes;
import graal.systems.notification.adapter.UserRepositoryAdapter;
import graal.systems.notification.port.NotificationManagerInputPort;
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.RbacService;
import graal.systems.core.InternalException;
import graal.systems.core.Tenant;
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
    private final RbacService rbacService;
    private final UserRepositoryAdapter userRepositoryAdapter;

    /**
     * A notification is a text put in somebody's console: {@code /tenant/admin}, and only to a person of the tenant.
     * The platform's own sends (run notifications) go through the input port, not through this route.
     */
    public Mono<ServerResponse> send(ServerRequest request) {
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant -> this.rbacService.doIfPermission(tenant, CommonActions.TENANT, tenant.getId(), CommonActions.TENANT_ADMIN,
                        Mono.defer(() -> request.bodyToMono(Notification.class))
                                // Mono<Void>: `then`, not `flatMap` — a Mono<Void> emits nothing, the flatMap never
                                // executed: notification stored, 200 with no body instead of 201 (2026-10-25).
                                // `then` INSIDE the flatMap: an absent body stays without a response, as before.
                                .flatMap(notification -> recipientOf(tenant, notification.getTo())
                                        .then(Mono.defer(() -> this.notificationManagerInputPort.sendNotification(tenant, notification)))
                                        .then(ServerResponse.status(HttpStatus.CREATED).build()))));
    }

    /** One refusal for an unknown person and for a person of another tenant: no oracle. */
    private Mono<Void> recipientOf(Tenant tenant, String to) {
        Mono<Boolean> known = to == null || to.isBlank() ? Mono.just(false)
                : this.userRepositoryAdapter.findUserById(tenant, to).hasElement()
                // the directory says "unknown" with an error; anything else stays an error
                .onErrorResume(InternalException.class, e -> "USER_NOT_FOUND".equals(e.getError().getCode())
                        ? Mono.just(false) : Mono.error(e));
        return known.flatMap(found -> found ? Mono.<Void>empty()
                : Mono.error(StandardErrorCodes.RECIPIENT_NOT_FOUND.wrapAsException(String.valueOf(to))));
    }

    public Mono<ServerResponse> findNotifications(ServerRequest request) {
        String raw = request.queryParam("size").orElse(String.valueOf(NotificationManagerInputPort.DEFAULT_SIZE));
        int size;
        try {
            size = Integer.parseInt(raw);
        } catch (NumberFormatException e) {
            size = 0;
        }
        if (size < 1 || size > NotificationManagerInputPort.INBOX_DEPTH) {
            return Mono.error(SharedErrorCodes.WRONG_TYPE_PARAMETER.wrapAsException("size", "integer from 1 to 100", raw));
        }
        int asked = size;
        return ReactiveSecurityContextHolder.getContext()
                .map(SecurityContext::getAuthentication)
                .flatMap(a -> {
                    InternalAuthentication authentication = (InternalAuthentication) a;

                    if (AuthenticationType.USER.equals(authentication.getType())) {
                        return this.tenantWebArgumentResolver.getTenant(request)
                                .flatMap(tenant ->
                                        this.notificationManagerInputPort.findNotificationsByUser(tenant, authentication.getUser().getId(), asked)
                                                .collectList()
                                                .flatMap(m -> ServerResponse.ok()
                                                        .contentType(Constants.DATA_NOTIFICATION)
                                                        .bodyValue(m)));
                    }
                    return Mono.error(SharedErrorCodes.G_UNAUTHORIZED.wrapAsException());
                });
    }
    
}
