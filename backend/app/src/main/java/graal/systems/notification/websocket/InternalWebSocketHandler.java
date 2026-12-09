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
 * Pousse au porteur du jeton SES notifications ({@code streamNotificationsByUser}), sur la
 * session déjà authentifiée par la chaîne de sécurité ({@link PushHandshakeFilter}).
 *
 * <ul>
 *   <li>un jeton d'UTILISATEUR seulement : un jeton machine n'a pas de boîte, la session est
 *       fermée en 1008 ;</li>
 *   <li>la session ne survit pas à son jeton : fermée en {@value #TOKEN_EXPIRED} à son
 *       {@code exp}. Le client se reconnecte avec un jeton rafraîchi. Avant, une connexion ouverte
 *       recevait des notifications indéfiniment après l'expiration, ou la révocation, du jeton.</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class InternalWebSocketHandler implements WebSocketHandler {

    /** Code de fermeture applicatif (plage 4000-4999 de la RFC 6455). */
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

    /** Le temps qui reste au jeton, {@code null} s'il n'a pas d'{@code exp} lisible. */
    static Duration remaining(InternalAuthentication authentication) {
        if (authentication.getPrincipal() instanceof Jwt jwt && jwt.getExpiresAt() != null) {
            return Duration.between(Instant.now(), jwt.getExpiresAt());
        }
        return null;
    }
}
