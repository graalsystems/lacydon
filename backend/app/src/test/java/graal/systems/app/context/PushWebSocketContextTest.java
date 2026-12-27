package graal.systems.app.context;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.notification.Notification;
import graal.systems.notification.port.NotificationManagerInputPort;
import graal.systems.notification.port.TenantManagerInputPort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpHeaders;
import org.springframework.web.reactive.socket.CloseStatus;
import org.springframework.web.reactive.socket.WebSocketHandler;
import org.springframework.web.reactive.socket.WebSocketMessage;
import org.springframework.web.reactive.socket.WebSocketSession;
import org.springframework.web.reactive.socket.client.ReactorNettyWebSocketClient;
import reactor.core.publisher.Mono;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The notification websocket {@code /push} (debt 16, 2026-10-03): reachable by a
 * BROWSER, which can set neither {@code Authorization} nor {@code X-Tenant}. The token goes through
 * {@code Sec-WebSocket-Protocol}, the tenant through {@code ?tenant=}, and the ordinary security
 * chain decides. Before: every browser handshake returned 401.
 */
class PushWebSocketContextTest extends FullContextTest {

    @LocalServerPort
    int port;

    @Autowired
    NotificationManagerInputPort notifications;

    @Autowired
    TenantManagerInputPort tenants;

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
    }

    private static String alice() {
        return FullContext.userToken(FullContext.REALM_A, "sub-a");
    }

    /** A handshake by WebTestClient: only the refusal status matters to us. */
    private int handshake(String query, String... protocols) {
        var request = this.client.get().uri("/push" + query)
                .header("Upgrade", "websocket").header("Connection", "Upgrade").header("Sec-WebSocket-Version", "13")
                .header("Sec-WebSocket-Key", Base64.getEncoder().encodeToString(
                        UUID.randomUUID().toString().substring(0, 16).getBytes(StandardCharsets.US_ASCII)));
        if (protocols.length > 0) {
            request = request.header("Sec-WebSocket-Protocol", String.join(", ", protocols));
        }
        return request.exchange().expectBody(String.class).returnResult().getStatus().value();
    }

    @Test
    @DisplayName("handshake refusal: without a token 401, token in the URL 400, two tokens 400, token from another realm 401")
    void handshakeRefusals() {
        String tenantA = "?tenant=" + FullContext.TENANT_A;
        assertThat(handshake(tenantA, "graal.push.v1")).as("without a token").isEqualTo(401);
        assertThat(handshake(tenantA + "&token=" + alice(), "graal.push.v1")).as("token in the URL").isEqualTo(400);
        assertThat(handshake(tenantA, "graal.push.v1", "graal.bearer." + alice(), "graal.bearer." + alice()))
                .as("two tokens").isEqualTo(400);
        assertThat(handshake("?tenant=" + FullContext.TENANT_B, "graal.push.v1", "graal.bearer." + alice()))
                .as("realm A token presented to tenant B").isEqualTo(401);
        assertThat(handshake(tenantA, "graal.push.v1", "graal.bearer.not-a-jwt")).as("unreadable token").isEqualTo(401);
    }

    @Test
    @DisplayName("token in Sec-WebSocket-Protocol: the session receives the notifications of ITS user, and the server only sends back graal.push.v1")
    void aBrowserReceivesItsOwnNotifications() {
        AtomicReference<String> selected = new AtomicReference<>();
        AtomicReference<String> received = new AtomicReference<>();
        String subject = "push-" + UUID.randomUUID();
        var tenant = this.tenants.findTenantById(FullContext.TENANT_A).block(Duration.ofSeconds(10));

        WebSocketHandler browser = new Offering(List.of("graal.push.v1", "graal.bearer." + alice()), session -> {
            selected.set(session.getHandshakeInfo().getSubProtocol());
            Mono<Void> send = Mono.delay(Duration.ofMillis(500))
                    // First a notification for SOMEONE ELSE: it must not arrive here.
                    .then(this.notifications.sendNotification(tenant, notification("c7-user-c", "for carole")))
                    .then(this.notifications.sendNotification(tenant, notification("c7-user-a", subject)));
            Mono<Void> first = session.receive().map(WebSocketMessage::getPayloadAsText).next()
                    .doOnNext(received::set).then();
            return Mono.when(send, first);
        });

        new ReactorNettyWebSocketClient()
                .execute(URI.create("ws://localhost:" + this.port + "/push?tenant=" + FullContext.TENANT_A), browser)
                .block(Duration.ofSeconds(20));

        assertThat(selected.get()).as("chosen subprotocol: never the token entry").isEqualTo("graal.push.v1");
        assertThat(received.get()).as("first message received").contains(subject).doesNotContain("for carole");
        assertThat(received.get()).as("which notification, and from which organization")
                .containsPattern("\"id\":\\d+").contains("\"tenant_id\":\"" + FullContext.TENANT_A + "\"");
    }

    @Test
    @DisplayName("a machine token has no inbox: session closed with 1008")
    void aMachineTokenIsClosed() {
        CloseStatus status = closeStatusOf(FullContext.clientToken(FullContext.REALM_A, "agent"));
        assertThat(status.getCode()).isEqualTo(CloseStatus.POLICY_VIOLATION.getCode());
    }

    @Test
    @DisplayName("the session does not outlive its token: closed with 4001 at its exp")
    void theSessionEndsWithItsToken() {
        String shortLived = FullContext.token(FullContext.REALM_A, "sub-a", FullContext.UI_CLIENT,
                Map.of("exp", Date.from(Instant.now().plusSeconds(3))));
        long start = System.nanoTime();
        CloseStatus status = closeStatusOf(shortLived);
        assertThat(status.getCode()).isEqualTo(4001);
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(15));
    }

    private CloseStatus closeStatusOf(String token) {
        AtomicReference<CloseStatus> status = new AtomicReference<>();
        WebSocketHandler browser = new Offering(List.of("graal.push.v1", "graal.bearer." + token),
                session -> session.receive().then().then(session.closeStatus()).doOnNext(status::set).then());
        new ReactorNettyWebSocketClient()
                .execute(URI.create("ws://localhost:" + this.port + "/push?tenant=" + FullContext.TENANT_A), HttpHeaders.EMPTY, browser)
                .block(Duration.ofSeconds(20));
        assertThat(status.get()).as("close status").isNotNull();
        return status.get();
    }

    private static Notification notification(String to, String subject) {
        Notification notification = new Notification();
        notification.setTo(to);
        notification.setSubject(subject);
        notification.setBody(subject);
        return notification;
    }

    /** A client that OFFERS these subprotocols, like {@code new WebSocket(url, protocols)}. */
    private record Offering(List<String> protocols, java.util.function.Function<WebSocketSession, Mono<Void>> body)
            implements WebSocketHandler {
        @Override
        public List<String> getSubProtocols() {
            return this.protocols;
        }

        @Override
        public Mono<Void> handle(WebSocketSession session) {
            return this.body.apply(session);
        }
    }
}
