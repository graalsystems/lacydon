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
 * The context of a request in EVERY log line it produces: the MDC carries {@value #TENANT_ID},
 * {@value #PRINCIPAL_TYPE}, {@value #PRINCIPAL_ID}, {@value #PROJECT_ID} (if it is in the path) and
 * {@value #ROUTE} (the contract template, {@code /api/v1/jobs/{jobId}}), next to the {@code traceId} and the
 * {@code spanId} set by Micrometer Tracing. In structured format ({@code GRAAL_LOG_FORMAT=ecs}…), these are
 * fields of the JSON line: Loki filters by tenant without parsing the text.
 *
 * <h2>How the MDC follows the request</h2>
 * <p>The MDC is a {@code ThreadLocal}, and a WebFlux request changes thread at every hop (Netty loop,
 * R2DBC connection, {@code boundedElastic}…). The values therefore live in the Reactor CONTEXT, under the key
 * of {@link Slf4jThreadLocalAccessor}; with {@code spring.reactor.context-propagation: auto}
 * ({@code application.yml}), Reactor copies them into the MDC of the thread that runs each operator, and
 * removes them on the way out. The accessor is registered once in the global {@link ContextRegistry}.</p>
 *
 * <h2>What never goes in (GDPR)</h2>
 * <p>{@value #PRINCIPAL_ID} is the identifier under which RBAC checks the caller (graal identifier of
 * the user, or {@code azp} of a machine client): never a user name, never an e-mail
 * address. No token, no body, no query.</p>
 *
 * <p>Order {@value #ORDER}: right after the security chain ({@code WebFilterChainProxy}, -100), which
 * authenticated the caller; before the audit log (0). The {@code WebExceptionHandler}s run OUTSIDE
 * the filter chain, hence outside this context: the error handler re-reads the same values from
 * the {@value #ATTRIBUTE} attribute of the exchange ({@link #withMdc}).</p>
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

    /** Idempotent: a second registration replaces the first (same key). */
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
                // A public route can carry a context WITHOUT authentication: never a map to null.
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

    /** The MDC entries of the request; an absent value is not written. */
    Map<String, String> describe(ServerHttpRequest request, Authentication authentication) {
        Map<String, String> mdc = new LinkedHashMap<>();
        if (authentication instanceof InternalAuthentication internal) {
            put(mdc, TENANT_ID, internal.getTenantId());
            put(mdc, PRINCIPAL_TYPE, internal.getType() == null ? null : internal.getType().name());
            put(mdc, PRINCIPAL_ID, AbstractRbacService.principalIdOf(internal));
        } else if (authentication instanceof SignatureAuthenticationToken) {
            // A signed device: its tenant was verified by the security chain from X-Tenant.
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
     * Runs {@code action} with the request's MDC set on the current thread, then restores the MDC to its previous
     * state. For code that runs outside the filter chain (error handlers).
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
