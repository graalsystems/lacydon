package graal.systems.system.api.mlflow;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.rest.TenantUtils;
import org.springframework.core.Ordered;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

/**
 * The tenant of an MLflow request comes from its PATH, {@code /mlflow/<tenant>/<project>/...}.
 *
 * <p>graal-api's security chain chooses the Keycloak realm from the {@code X-Tenant}
 * header ({@code TenantBasedReactiveAuthenticationManagerResolver}). The {@code mlflow}
 * client only knows how to set one header, {@code Authorization: Bearer
 * $MLFLOW_TRACKING_TOKEN}: the tracking URL therefore carries the tenant, and this filter copies it into
 * {@code X-Tenant} BEFORE the security chain (order {@value #ORDER}, the chain is at -100).</p>
 *
 * <p>The value supplied by the caller is OVERWRITTEN, never completed: the tenant in whose
 * name the token is validated is exactly the one the proxy then uses. A token of realm
 * A on a path of tenant B is therefore refused by the chain (401), as on {@code /api/v1}.
 * No other route is affected.</p>
 */
public class MlflowTenantHeaderFilter implements WebFilter, Ordered {

    static final int ORDER = -200;

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        String tenant = tenantOf(exchange.getRequest().getPath().pathWithinApplication().value());
        if (tenant == null) {
            return chain.filter(exchange);
        }
        ServerHttpRequest request = exchange.getRequest().mutate()
                .headers(h -> h.set(TenantUtils.X_TENANT_ID, tenant))
                .build();
        return chain.filter(exchange.mutate().request(request).build());
    }

    /** The tenant of {@code /mlflow/<tenant>/<project>/...}, or {@code null} outside this prefix. */
    static String tenantOf(String path) {
        if (!path.startsWith("/mlflow/")) {
            return null;
        }
        String[] segments = path.split("/", 5);
        if (segments.length < 5 || segments[2].isBlank() || segments[3].isBlank()) {
            return null;
        }
        return segments[2];
    }

    @Override
    public int getOrder() {
        return ORDER;
    }
}
