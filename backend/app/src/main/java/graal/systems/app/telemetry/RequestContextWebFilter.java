package graal.systems.app.telemetry;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.app.audit.AuditRoutes;
import graal.systems.app.disabled.ContractOperations;
import graal.systems.core.InternalAuthentication;
import graal.systems.core.SignatureAuthenticationToken;
import graal.systems.security.rbac.AbstractRbacService;
import io.micrometer.context.ContextRegistry;
import io.micrometer.context.integration.Slf4jThreadLocalAccessor;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Le contexte d'une requête dans CHAQUE ligne de journal qu'elle produit : le MDC porte {@value #TENANT_ID},
 * {@value #PRINCIPAL_TYPE}, {@value #PRINCIPAL_ID}, {@value #PROJECT_ID} (s'il est dans le chemin) et
 * {@value #ROUTE} (le gabarit du contrat, {@code /api/v1/jobs/{jobId}}), à côté du {@code traceId} et du
 * {@code spanId} que pose Micrometer Tracing. En format structuré ({@code GRAAL_LOG_FORMAT=ecs}…), ce sont
 * des champs de la ligne JSON : Loki filtre par locataire sans analyser le texte.
 *
 * <h2>Comment le MDC suit la requête</h2>
 * <p>Le MDC est un {@code ThreadLocal}, et une requête WebFlux change de fil à chaque saut (boucle Netty,
 * connexion R2DBC, {@code boundedElastic}…). Les valeurs vivent donc dans le CONTEXTE Reactor, sous la clé
 * de {@link Slf4jThreadLocalAccessor} ; avec {@code spring.reactor.context-propagation: auto}
 * ({@code application.yml}), Reactor les recopie dans le MDC du fil qui exécute chaque opérateur, et les
 * retire en sortant. L'accesseur est enregistré une fois dans le {@link ContextRegistry} global.</p>
 *
 * <h2>Ce qui n'y entre jamais (RGPD)</h2>
 * <p>{@value #PRINCIPAL_ID} est l'identifiant sous lequel le RBAC vérifie l'appelant (identifiant graal de
 * l'utilisateur, ou {@code azp} d'un client machine) : jamais un nom d'utilisateur, jamais une adresse de
 * courriel. Ni jeton, ni corps, ni query.</p>
 *
 * <p>Ordre {@value #ORDER} : juste après la chaîne de sécurité ({@code WebFilterChainProxy}, -100), qui a
 * authentifié l'appelant ; avant le journal d'audit (0). Les {@code WebExceptionHandler} s'exécutent HORS de
 * la chaîne des filtres, donc hors de ce contexte : le gestionnaire des erreurs relit les mêmes valeurs dans
 * l'attribut {@value #ATTRIBUTE} de l'échange ({@link #withMdc}).</p>
 */
@Component
public class RequestContextWebFilter implements WebFilter, Ordered {

    public static final int ORDER = -99;

    public static final String TENANT_ID = "tenant_id";
    public static final String PRINCIPAL_TYPE = "principal_type";
    public static final String PRINCIPAL_ID = "principal_id";
    public static final String PROJECT_ID = "project_id";
    public static final String ROUTE = "route";
    public static final List<String> KEYS = List.of(TENANT_ID, PRINCIPAL_TYPE, PRINCIPAL_ID, PROJECT_ID, ROUTE);

    public static final String ATTRIBUTE = RequestContextWebFilter.class.getName() + ".mdc";

    static {
        registerMdcAccessor();
    }

    private final AuditRoutes routes = AuditRoutes.fromContract();

    /** Idempotent : un second enregistrement remplace le premier (même clé). */
    static void registerMdcAccessor() {
        ContextRegistry.getInstance().registerThreadLocalAccessor(new Slf4jThreadLocalAccessor(KEYS.toArray(String[]::new)));
    }

    @Override
    public int getOrder() {
        return ORDER;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        return ReactiveSecurityContextHolder.getContext()
                // Une route publique peut porter un contexte SANS authentification : jamais un map vers null.
                .flatMap(security -> Mono.justOrEmpty(security.getAuthentication()))
                .map(Optional::of)
                .defaultIfEmpty(Optional.empty())
                .flatMap(authentication -> {
                    Map<String, String> mdc = describe(exchange.getRequest(), authentication.orElse(null));
                    exchange.getAttributes().put(ATTRIBUTE, mdc);
                    if (mdc.isEmpty()) {
                        return chain.filter(exchange);
                    }
                    return chain.filter(exchange).contextWrite(context -> context.put(Slf4jThreadLocalAccessor.KEY, mdc));
                });
    }

    /** Les entrées du MDC de la requête ; une valeur absente n'est pas écrite. */
    Map<String, String> describe(ServerHttpRequest request, Authentication authentication) {
        Map<String, String> mdc = new LinkedHashMap<>();
        if (authentication instanceof InternalAuthentication internal) {
            put(mdc, TENANT_ID, internal.getTenantId());
            put(mdc, PRINCIPAL_TYPE, internal.getType() == null ? null : internal.getType().name());
            put(mdc, PRINCIPAL_ID, AbstractRbacService.principalIdOf(internal));
        } else if (authentication instanceof SignatureAuthenticationToken) {
            // Un appareil signé : son locataire a été vérifié par la chaîne de sécurité depuis X-Tenant.
            put(mdc, TENANT_ID, request.getHeaders().getFirst("X-Tenant"));
            put(mdc, PRINCIPAL_TYPE, "DEVICE");
        }
        String path = request.getPath().pathWithinApplication().value();
        if (path.startsWith(ContractOperations.PREFIX + "/") && request.getMethod() != null) {
            AuditRoutes.Route route = this.routes.resolve(request.getMethod(), path, request.getQueryParams());
            put(mdc, ROUTE, route.template());
            String projectId = route.projectId();
            if (projectId == null && "project".equals(route.resourceType())) {
                projectId = route.resourceId();
            }
            put(mdc, PROJECT_ID, projectId);
        }
        return mdc;
    }

    private static void put(Map<String, String> mdc, String key, String value) {
        if (value != null && !value.isBlank()) {
            mdc.put(key, value.length() > 255 ? value.substring(0, 255) : value);
        }
    }

    /**
     * Exécute {@code action} avec le MDC de la requête posé sur le fil courant, puis rend au MDC son état
     * d'avant. Pour le code qui s'exécute hors de la chaîne des filtres (gestionnaires d'erreurs).
     */
    public static void withMdc(ServerWebExchange exchange, Runnable action) {
        Map<String, String> mdc = exchange.getAttribute(ATTRIBUTE);
        if (mdc == null || mdc.isEmpty()) {
            action.run();
            return;
        }
        Map<String, String> previous = new HashMap<>();
        for (String key : KEYS) {
            previous.put(key, MDC.get(key));
            String value = mdc.get(key);
            if (value == null) {
                MDC.remove(key);
            } else {
                MDC.put(key, value);
            }
        }
        try {
            action.run();
        } finally {
            for (String key : KEYS) {
                String value = previous.get(key);
                if (value == null) {
                    MDC.remove(key);
                } else {
                    MDC.put(key, value);
                }
            }
        }
    }
}
