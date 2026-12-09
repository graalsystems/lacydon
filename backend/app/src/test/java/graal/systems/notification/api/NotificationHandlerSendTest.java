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
 * {@code POST /notifications} ({@code sendNotification}) sur la VRAIE route
 * ({@code RestApiConfig#notificationApiRouterFunction}) et le vrai handler. Le port rend un {@code Mono<Void>} :
 * avec {@code .flatMap(m -> ServerResponse.status(CREATED)…)}, le flatMap ne s'exécutait jamais et la
 * notification rangée répondait 200 sans corps ; le contrat dit 201. Défaut du 2026-10-25 (le serveur MCP
 * l'avait relevé : « la route répond 200 là où le contrat dit 201 »).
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
        this.client = WebTestClient.bindToRouterFunction(new RestApiConfig(JsonMapper.builder().build())
                .notificationApiRouterFunction(Mockito.mock(MessageHandler.class),
                        new NotificationHandler(this.tenants, this.notifications),
                        Mockito.mock(VerificationHandler.class))).build();
    }

    @Test
    @DisplayName("POST /notifications réussi : 201, plus un 200 vide")
    void sendingANotificationAnswers201() {
        Mockito.when(this.notifications.sendNotification(ArgumentMatchers.any(), ArgumentMatchers.any())).thenReturn(Mono.empty());

        this.client.post().uri("/api/v1/notifications").header("X-Tenant", "energie-demo")
                .accept(Constants.DATA_NOTIFICATION).contentType(Constants.DATA_NOTIFICATION)
                .bodyValue("{\"to\":\"usr-alice\",\"subject\":\"job\",\"body\":\"terminé\"}")
                .exchange()
                .expectStatus().isCreated();

        ArgumentCaptor<Notification> sent = ArgumentCaptor.forClass(Notification.class);
        Mockito.verify(this.notifications).sendNotification(ArgumentMatchers.any(), sent.capture());
        assertThat(sent.getValue().getTo()).isEqualTo("usr-alice");
    }
}
