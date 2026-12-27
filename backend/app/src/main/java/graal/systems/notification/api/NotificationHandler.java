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
import graal.systems.notification.Sender;
import graal.systems.notification.adapter.IdentityRepositoryAdapter;
import graal.systems.notification.adapter.UserRepositoryAdapter;
import graal.systems.notification.port.NotificationManagerInputPort;
import graal.systems.security.rbac.AbstractRbacService;
import graal.systems.security.rbac.CallerIdentity;
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.RbacService;
import graal.systems.security.rbac.Scope;
import graal.systems.core.InternalException;
import graal.systems.core.Identity;
import graal.systems.core.Tenant;
import graal.systems.core.User;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;

import java.util.List;

@Slf4j
@Component
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class NotificationHandler {

    /** In {@code vars}: the project a notification is about. */
    static final String PROJECT = "project_id";

    /** What makes somebody a writer of a project: those who only read it have nothing to announce. */
    private static final List<String> WRITES = List.of(CommonActions.PROJECT_EDIT, CommonActions.JOB_EDIT,
            CommonActions.WORKFLOW_EDIT, CommonActions.RUN_CREATE);

    private final TenantWebArgumentResolver tenantWebArgumentResolver;
    private final NotificationManagerInputPort notificationManagerInputPort;
    private final RbacService rbacService;
    private final UserRepositoryAdapter userRepositoryAdapter;
    private final IdentityRepositoryAdapter identityRepositoryAdapter;

    /**
     * A notification is a text put in somebody's console. {@code /tenant/admin} sends one to any person of the tenant.
     * Whoever changes or runs something in a project tells the people who read that project, and them only: it is how
     * the MCP server signals each write of an agent (ADR 0012), with the rights of its caller.
     * The platform's own sends (run notifications) go through the input port, not through this route.
     */
    public Mono<ServerResponse> send(ServerRequest request) {
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant -> this.rbacService.hasPermission(tenant, CommonActions.TENANT, tenant.getId(), CommonActions.TENANT_ADMIN)
                        .flatMap(administrator -> request.bodyToMono(Notification.class)
                                // Without a body, there is no project to have a right on.
                                .switchIfEmpty(administrator ? Mono.empty() : refused())
                                // Mono<Void>: `then`, not `flatMap` — a Mono<Void> emits nothing, the flatMap never
                                // executed: notification stored, 200 with no body instead of 201 (2026-10-25).
                                // `then` INSIDE the flatMap: an absent body stays without a response, as before.
                                .flatMap(notification -> (administrator ? personOfTheTenant(tenant, notification.getTo())
                                        : personOfTheProject(tenant, notification))
                                        .then(Mono.defer(() -> signed(tenant, notification)))
                                        .flatMap(signed -> this.notificationManagerInputPort.sendNotification(tenant, signed))
                                        .then(ServerResponse.status(HttpStatus.CREATED).build()))));
    }

    /** The recipient is told which account wrote; without a sender, a notification is the platform's own. */
    private Mono<Notification> signed(Tenant tenant, Notification notification) {
        return this.rbacService.callerIdentity()
                .switchIfEmpty(Mono.error(() -> SharedErrorCodes.G_UNAUTHORIZED.wrapAsException()))
                .flatMap(caller -> {
                    notification.setSender(null);
                    if (caller.platform()) {
                        return Mono.just(notification);
                    }
                    if (caller.id() == null) {
                        return Mono.error(SharedErrorCodes.G_UNAUTHORIZED.wrapAsException());
                    }
                    return nameOf(tenant, caller).defaultIfEmpty(caller.id()).map(name -> {
                        notification.setSender(new Sender(caller.type(), caller.id(), name));
                        return notification;
                    });
                });
    }

    /** The user name rather than the first and last names, which people may change themselves. */
    private Mono<String> nameOf(Tenant tenant, CallerIdentity caller) {
        Mono<String> name = AbstractRbacService.PRINCIPAL_TYPE_USER.equals(caller.type())
                ? this.userRepositoryAdapter.findUserById(tenant, caller.id()).mapNotNull(User::getUsername)
                : this.identityRepositoryAdapter.findIdentityById(tenant, caller.id()).mapNotNull(Identity::getName);
        // An application or a platform administrator is not in these lists: the identifier names them.
        return name.filter(StringUtils::isNotBlank)
                .onErrorResume(InternalException.class, e -> Mono.empty());
    }

    private static <T> Mono<T> refused() {
        return Mono.error(() -> SharedErrorCodes.UNAUTHORIZED.wrapAsException(CommonActions.TENANT_ADMIN));
    }

    /** One refusal for an unknown person and for a person of another tenant: no oracle. */
    private Mono<Void> personOfTheTenant(Tenant tenant, String to) {
        return exists(tenant, to).flatMap(found -> found ? Mono.<Void>empty()
                : Mono.error(StandardErrorCodes.RECIPIENT_NOT_FOUND.wrapAsException(String.valueOf(to))));
    }

    /** The caller changes or runs something in the project the notification names, and its recipient reads that project. */
    private Mono<Void> personOfTheProject(Tenant tenant, Notification notification) {
        Object named = notification.getVars() == null ? null : notification.getVars().get(PROJECT);
        if (!(named instanceof String project) || project.isBlank()) {
            return refused();
        }
        String to = notification.getTo();
        // One refusal again, whether the person is unknown or does not read the project.
        Mono<Void> recipient = exists(tenant, to)
                .flatMap(found -> !found ? Mono.just(false)
                        : this.rbacService.grantedResources(tenant, CommonActions.PROJECT, CommonActions.PROJECT_READ,
                        AbstractRbacService.PRINCIPAL_TYPE_USER, to).map(read -> read.covers(project)))
                .flatMap(reads -> reads ? Mono.<Void>empty()
                        : Mono.error(StandardErrorCodes.RECIPIENT_NOT_IN_PROJECT.wrapAsException(String.valueOf(to), project)));
        return this.rbacService.doIfAnyPermissions(tenant, WRITES.stream()
                .map(action -> Scope.of(CommonActions.PROJECT, project, action)).toList(), recipient);
    }

    private Mono<Boolean> exists(Tenant tenant, String to) {
        return to == null || to.isBlank() ? Mono.just(false)
                : Mono.defer(() -> this.userRepositoryAdapter.findUserById(tenant, to)).hasElement()
                // the directory says "unknown" with an error; anything else stays an error
                .onErrorResume(InternalException.class, e -> "USER_NOT_FOUND".equals(e.getError().getCode())
                        ? Mono.just(false) : Mono.error(e));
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
