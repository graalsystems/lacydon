package graal.systems.notification.websocket;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.rest.TenantUtils;
import org.apache.commons.lang3.StringUtils;
import org.springframework.core.Ordered;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

import java.util.ArrayList;
import java.util.List;

/**
 * La poignée de main du websocket de notifications ({@value #PATH}) porte son jeton dans
 * {@code Sec-WebSocket-Protocol}, JAMAIS dans l'URL (dette 16, 2026-10-03).
 *
 * <p>Un navigateur ne sait poser aucun en-tête sur un {@code new WebSocket(url, protocols)} : ni
 * {@code Authorization}, ni {@code X-Tenant}. La chaîne de sécurité ({@code anyExchange().authenticated()})
 * refusait donc TOUTE poignée de main venue d'un navigateur, et l'ancien jeton en {@code ?token=}
 * n'était lu qu'après elle — code mort, et qui aurait écrit le jeton dans le journal d'accès de
 * l'ingress le jour où la route aurait été publiée. Le client offre :</p>
 * <pre>new WebSocket("wss://app.&lt;domaine&gt;/push?tenant=&lt;locataire&gt;", ["graal.push.v1", "graal.bearer." + jeton])</pre>
 *
 * <p>Ce filtre (ordre {@value #ORDER}, avant la chaîne à -100) recopie le jeton dans
 * {@code Authorization} et le locataire de la requête dans {@code X-Tenant} (écrasé, comme pour
 * MLflow), puis RETIRE l'entrée du jeton de {@code Sec-WebSocket-Protocol} : le serveur ne renvoie
 * que {@value #PROTOCOL} ({@link InternalWebSocketHandler#getSubProtocols()}), jamais le jeton. Le
 * reste est l'authentification ordinaire : realm du locataire, jeton d'un autre realm refusé (401).</p>
 *
 * <p>Refusés en 400 : un jeton dans l'URL ({@code ?token=}), deux jetons offerts, un jeton offert
 * en plus d'un {@code Authorization}. Un client hors navigateur peut toujours poser
 * {@code Authorization} et {@code X-Tenant} lui-même.</p>
 */
public class PushHandshakeFilter implements WebFilter, Ordered {

    public static final String PATH = "/push";
    public static final String PROTOCOL = "graal.push.v1";
    public static final String BEARER_PREFIX = "graal.bearer.";
    static final String SEC_WEBSOCKET_PROTOCOL = "Sec-WebSocket-Protocol";
    static final int ORDER = -200;

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        ServerHttpRequest request = exchange.getRequest();
        if (!PATH.equals(request.getPath().pathWithinApplication().value())) {
            return chain.filter(exchange);
        }
        if (request.getQueryParams().containsKey("token")) {
            return refuse(exchange);
        }
        List<String> kept = new ArrayList<>();
        List<String> bearers = new ArrayList<>();
        for (String value : request.getHeaders().getValuesAsList(SEC_WEBSOCKET_PROTOCOL)) {
            String protocol = value.trim();
            if (protocol.startsWith(BEARER_PREFIX)) {
                bearers.add(protocol.substring(BEARER_PREFIX.length()));
            } else if (!protocol.isEmpty()) {
                kept.add(protocol);
            }
        }
        boolean hasAuthorization = request.getHeaders().containsHeader(HttpHeaders.AUTHORIZATION);
        if (bearers.size() > 1 || (bearers.size() == 1 && (hasAuthorization || bearers.getFirst().isBlank()))) {
            return refuse(exchange);
        }
        String tenant = request.getQueryParams().getFirst("tenant");
        ServerHttpRequest mutated = request.mutate()
                .headers(h -> {
                    h.remove(SEC_WEBSOCKET_PROTOCOL);
                    if (!kept.isEmpty()) {
                        h.set(SEC_WEBSOCKET_PROTOCOL, String.join(", ", kept));
                    }
                    if (!bearers.isEmpty()) {
                        h.set(HttpHeaders.AUTHORIZATION, "Bearer " + bearers.getFirst());
                    }
                    if (StringUtils.isNotBlank(tenant)) {
                        h.set(TenantUtils.X_TENANT_ID, tenant);
                    }
                })
                .build();
        return chain.filter(exchange.mutate().request(mutated).build());
    }

    private static Mono<Void> refuse(ServerWebExchange exchange) {
        exchange.getResponse().setStatusCode(HttpStatus.BAD_REQUEST);
        return exchange.getResponse().setComplete();
    }

    @Override
    public int getOrder() {
        return ORDER;
    }
}
