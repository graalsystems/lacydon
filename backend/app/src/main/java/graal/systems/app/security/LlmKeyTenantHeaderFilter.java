package graal.systems.app.security;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.ai.domain.LlmKeys;
import graal.systems.rest.TenantUtils;
import graal.systems.rest.security.TenantBasedReactiveAuthenticationManagerResolver;
import org.springframework.core.Ordered;
import org.springframework.http.HttpHeaders;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

/**
 * Le locataire d'une requête présentée avec une clé de projet de la passerelle LLM vient de la CLÉ
 * ({@code gk1.<locataire>.<id>.<secret>}, ADR 0080) : un client OpenAI ne sait poser qu'un en-tête,
 * {@code Authorization}. Ce filtre recopie ce locataire dans {@code X-Tenant} AVANT la chaîne de
 * sécurité (ordre {@value #ORDER}, la chaîne est à -100), comme {@code MlflowTenantHeaderFilter} le fait
 * depuis le chemin.
 *
 * <p>La valeur fournie par l'appelant est ÉCRASÉE : la clé est vérifiée ensuite contre ce même locataire
 * ({@code LlmKeyAuthenticator}). Aucune autre route n'est touchée — hors de {@code /api/v1/llm/v1/}, la
 * clé n'est pas lue du tout.</p>
 */
@Component
public class LlmKeyTenantHeaderFilter implements WebFilter, Ordered {

    static final int ORDER = -200;

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        String authorization = exchange.getRequest().getHeaders().getFirst(HttpHeaders.AUTHORIZATION);
        if (authorization == null || !authorization.startsWith("Bearer " + LlmKeys.PREFIX)
                || !TenantBasedReactiveAuthenticationManagerResolver.isLlmKeyPath(exchange)) {
            return chain.filter(exchange);
        }
        String tenant = LlmKeys.tenantOf(authorization.substring("Bearer ".length()).trim()).orElse(null);
        if (tenant == null) {
            return chain.filter(exchange);
        }
        ServerHttpRequest request = exchange.getRequest().mutate()
                .headers(h -> h.set(TenantUtils.X_TENANT_ID, tenant))
                .build();
        return chain.filter(exchange.mutate().request(request).build());
    }

    @Override
    public int getOrder() {
        return ORDER;
    }
}
