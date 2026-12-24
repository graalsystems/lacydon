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
 * The tenant of a request presented with a project key of the LLM gateway comes from the KEY
 * ({@code gk1.<tenant>.<id>.<secret>}, ADR 0080): an OpenAI client can only set one header,
 * {@code Authorization}. This filter copies that tenant into {@code X-Tenant} BEFORE the security
 * chain (order {@value #ORDER}, the chain is at -100), as {@code MlflowTenantHeaderFilter} does
 * from the path.
 *
 * <p>The value supplied by the caller is OVERWRITTEN: the key is then verified against that same tenant
 * ({@code LlmKeyAuthenticator}). No other route is affected — outside {@code /api/v1/llm/v1/}, the
 * key is not read at all.</p>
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
