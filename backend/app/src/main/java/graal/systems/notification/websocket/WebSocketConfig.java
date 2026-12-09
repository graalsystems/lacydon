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

import org.springframework.boot.context.TypeExcludeFilter;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.FilterType;
import org.springframework.web.reactive.HandlerMapping;
import org.springframework.web.reactive.handler.SimpleUrlHandlerMapping;
import org.springframework.web.reactive.socket.WebSocketHandler;
import org.springframework.web.reactive.socket.server.WebSocketService;
import org.springframework.web.reactive.socket.server.support.HandshakeWebSocketService;
import org.springframework.web.reactive.socket.server.support.WebSocketHandlerAdapter;
import org.springframework.web.reactive.socket.server.upgrade.ReactorNettyRequestUpgradeStrategy;

import java.util.Map;

/**
 * Le websocket de notifications {@code /push}, hors contrat {@code /api/v1}.
 *
 * <p>Authentifié par la chaîne de sécurité ORDINAIRE, comme toute route : le jeton arrive dans
 * {@code Sec-WebSocket-Protocol} et {@link PushHandshakeFilter} le recopie dans
 * {@code Authorization} avant elle. La stratégie de mise à niveau est donc celle de Reactor Netty,
 * sans authentification propre — l'ancienne ({@code OAuth2RequestUpgradeStrategy}) relisait un
 * {@code ?token=} que la chaîne ne laissait jamais arriver jusqu'à elle (dette 16).</p>
 */
@Configuration
@ComponentScan(basePackageClasses = WebSocketConfig.class,
        excludeFilters = @ComponentScan.Filter(type = FilterType.CUSTOM, classes = TypeExcludeFilter.class))
public class WebSocketConfig {

    @Bean
    public PushHandshakeFilter pushHandshakeFilter() {
        return new PushHandshakeFilter();
    }

    @Bean
    public WebSocketService webSocketService() {
        return new HandshakeWebSocketService(new ReactorNettyRequestUpgradeStrategy());
    }

    @Bean
    public WebSocketHandlerAdapter handlerAdapter(WebSocketService webSocketService) {
        return new WebSocketHandlerAdapter(webSocketService);
    }

    @Bean
    public HandlerMapping handlerMapping(InternalWebSocketHandler internalWebSocketHandler) {
        Map<String, WebSocketHandler> map = Map.of(PushHandshakeFilter.PATH, internalWebSocketHandler);
        int order = -1; // before annotated controllers

        return new SimpleUrlHandlerMapping(map, order);
    }
}
