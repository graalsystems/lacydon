package graal.systems.notification.websocket;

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

import graal.systems.core.InternalAuthentication;
import graal.systems.notification.port.NotificationManagerInputPort;
import graal.systems.notification.port.TenantManagerInputPort;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.socket.CloseStatus;
import org.springframework.web.reactive.socket.WebSocketHandler;
import org.springframework.web.reactive.socket.WebSocketMessage;
import org.springframework.web.reactive.socket.WebSocketSession;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Pushes to the token holder THEIR notifications ({@code streamNotificationsByUser}), on the
 * session already authenticated by the security chain ({@link PushHandshakeFilter}).
 *
 * <ul>
 *   <li>a USER token only: a machine token has no inbox, the session is
 *       closed with 1008;</li>
 *   <li>the session does not outlive its token: closed with {@value #TOKEN_EXPIRED} at its
 *       {@code exp}. The client reconnects with a refreshed token. Before, an open connection
 *       received notifications indefinitely after the token's expiry, or revocation.</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class InternalWebSocketHandler implements WebSocketHandler {

    /** Application close code (range 4000-4999 of RFC 6455). */
    static final int TOKEN_EXPIRED = 4001;

    private final NotificationManagerInputPort notificationManagerInputPort;
    private final TenantManagerInputPort tenantManagerInputPort;
    private final ObjectMapper objectMapper;

    @Override
    public List<String> getSubProtocols() {
        return List.of(PushHandshakeFilter.PROTOCOL);
    }

    @Override
    public Mono<Void> handle(WebSocketSession session) {
        return session.getHandshakeInfo().getPrincipal()
                .filter(InternalAuthentication.class::isInstance)
                .cast(InternalAuthentication.class)
                .filter(authentication -> authentication.getUser() != null && authentication.getUser().getId() != null)
                .map(Optional::of)
                .defaultIfEmpty(Optional.empty())
                .flatMap(found -> found.isEmpty()
                        ? session.close(CloseStatus.POLICY_VIOLATION.withReason("user token required"))
                        : stream(session, found.get()));
    }

    private Mono<Void> stream(WebSocketSession session, InternalAuthentication authentication) {
        Duration remaining = remaining(authentication);
        if (remaining != null && remaining.isNegative()) {
            return session.close(new CloseStatus(TOKEN_EXPIRED, "token expired"));
        }
        log.debug("Websocket connected for {}", authentication.getUser().getId());
        return this.tenantManagerInputPort.findTenantById(authentication.getTenantId())
                .flatMap(tenant -> {
                    Flux<WebSocketMessage> messages =
                            this.notificationManagerInputPort
                                    .streamNotificationsByUser(tenant, authentication.getUser().getId())
                                    .map(value -> {
                                        try {
                                            return objectMapper.writeValueAsString(value);
                                        } catch (JacksonException e) {
                                            throw new RuntimeException(e);
                                        }
                                    })
                                    .onErrorContinue((t, o) -> log.error("Can not send notification", t))
                                    .map(session::textMessage);
                    if (remaining == null) {
                        return session.send(messages);
                    }
                    return session.send(messages.take(remaining))
                            .then(session.close(new CloseStatus(TOKEN_EXPIRED, "token expired")));
                });
    }

    /** The time the token has left, {@code null} if it has no readable {@code exp}. */
    static Duration remaining(InternalAuthentication authentication) {
        if (authentication.getPrincipal() instanceof Jwt jwt && jwt.getExpiresAt() != null) {
            return Duration.between(Instant.now(), jwt.getExpiresAt());
        }
        return null;
    }
}
