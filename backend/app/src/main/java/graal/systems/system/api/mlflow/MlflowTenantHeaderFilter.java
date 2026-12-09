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
 * Le locataire d'une requete MLflow vient de son CHEMIN, {@code /mlflow/<locataire>/<projet>/...}.
 *
 * <p>La chaine de securite de graal-api choisit le realm Keycloak d'apres l'en-tete
 * {@code X-Tenant} ({@code TenantBasedReactiveAuthenticationManagerResolver}). Le client
 * {@code mlflow} ne sait poser qu'un en-tete, {@code Authorization: Bearer
 * $MLFLOW_TRACKING_TOKEN} : l'URL de suivi porte donc le locataire, et ce filtre le recopie dans
 * {@code X-Tenant} AVANT la chaine de securite (ordre {@value #ORDER}, la chaine est a -100).</p>
 *
 * <p>La valeur fournie par l'appelant est ECRASEE, jamais completee : le locataire au nom
 * duquel le jeton est valide est exactement celui que le proxy utilise ensuite. Un jeton du realm
 * A sur un chemin du locataire B est donc refuse par la chaine (401), comme sur {@code /api/v1}.
 * Aucune autre route n'est touchee.</p>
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

    /** Le locataire de {@code /mlflow/<locataire>/<projet>/...}, ou {@code null} hors de ce prefixe. */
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
