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
 * The {@code /push} notification websocket, outside the {@code /api/v1} contract.
 *
 * <p>Authenticated by the ORDINARY security chain, like any route: the token arrives in
 * {@code Sec-WebSocket-Protocol} and {@link PushHandshakeFilter} copies it into
 * {@code Authorization} before it. The upgrade strategy is therefore that of Reactor Netty,
 * with no authentication of its own — the old one ({@code OAuth2RequestUpgradeStrategy}) re-read a
 * {@code ?token=} that the chain never let reach it (debt 16).</p>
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
