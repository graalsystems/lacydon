package graal.systems.notification.api;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.core.User;
import graal.systems.notification.adapter.IdentityRepositoryAdapter;
import graal.systems.notification.adapter.UserRepositoryAdapter;
import graal.systems.security.rbac.CallerIdentity;
import graal.systems.security.rbac.RbacService;
import graal.systems.notification.Notification;
import graal.systems.notification.port.NotificationManagerInputPort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Mono;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code POST /notifications} ({@code sendNotification}) on the REAL route
 * ({@code RestApiConfig#notificationApiRouterFunction}) and the real handler. The port returns a
 * {@code Mono<Void>}:
 * with {@code .flatMap(m -> ServerResponse.status(CREATED)…)}, the flatMap never executed and the
 * stored notification answered 200 with no body; the contract says 201. Defect of 2026-10-25 (the MCP server
 * had noticed it: "the route answers 200 where the contract says 201").
 */
class NotificationHandlerSendTest {

    private final TenantWebArgumentResolver tenants = Mockito.mock(TenantWebArgumentResolver.class);
    private final NotificationManagerInputPort notifications = Mockito.mock(NotificationManagerInputPort.class);
    private WebTestClient client;

    @BeforeEach
    void before() {
        Tenant tenant = new Tenant();
        tenant.setId("energie-demo");
        Mockito.when(this.tenants.getTenant(ArgumentMatchers.any())).thenReturn(Mono.just(tenant));
        RbacService rbac = Mockito.mock(RbacService.class);
        Mockito.when(rbac.hasPermission(ArgumentMatchers.any(Tenant.class), ArgumentMatchers.anyString(), ArgumentMatchers.anyString(),
                ArgumentMatchers.anyString())).thenReturn(Mono.just(true));
        Mockito.when(rbac.callerIdentity()).thenReturn(Mono.just(new CallerIdentity("user", "usr-bob", false, false)));
        UserRepositoryAdapter users = Mockito.mock(UserRepositoryAdapter.class);
        Mockito.when(users.findUserById(ArgumentMatchers.any(), ArgumentMatchers.any())).thenReturn(Mono.just(new User()));
        this.client = WebTestClient.bindToRouterFunction(new RestApiConfig(JsonMapper.builder().build())
                .notificationApiRouterFunction(Mockito.mock(MessageHandler.class),
                        new NotificationHandler(this.tenants, this.notifications, rbac, users,
                                Mockito.mock(IdentityRepositoryAdapter.class)),
                        Mockito.mock(VerificationHandler.class))).build();
    }

    @Test
    @DisplayName("successful POST /notifications: 201, no longer an empty 200")
    void sendingANotificationAnswers201() {
        Mockito.when(this.notifications.sendNotification(ArgumentMatchers.any(), ArgumentMatchers.any())).thenReturn(Mono.empty());

        this.client.post().uri("/api/v1/notifications").header("X-Tenant", "energie-demo")
                .accept(Constants.DATA_NOTIFICATION).contentType(Constants.DATA_NOTIFICATION)
                .bodyValue("{\"to\":\"usr-alice\",\"subject\":\"job\",\"body\":\"done\"}")
                .exchange()
                .expectStatus().isCreated();

        ArgumentCaptor<Notification> sent = ArgumentCaptor.forClass(Notification.class);
        Mockito.verify(this.notifications).sendNotification(ArgumentMatchers.any(), sent.capture());
        assertThat(sent.getValue().getTo()).isEqualTo("usr-alice");
    }
}
