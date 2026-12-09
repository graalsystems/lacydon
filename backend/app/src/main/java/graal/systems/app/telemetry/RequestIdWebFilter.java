package graal.systems.app.telemetry;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import io.micrometer.tracing.Span;
import io.micrometer.tracing.TraceContext;
import io.micrometer.tracing.handler.TracingObservationHandler;
import org.springframework.core.Ordered;
import org.springframework.http.server.reactive.observation.ServerRequestObservationContext;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

/**
 * L'identifiant d'une requête, UN pour toutes ses traces : l'en-tête de réponse {@value #HEADER}, le
 * {@code traceId} du corps d'une erreur 500/503/504, la colonne {@code request_id} du journal d'audit et le
 * journal d'accès Netty portent la même valeur.
 *
 * <p>C'est le {@code traceId} OpenTelemetry de la requête (32 caractères hexadécimaux) : il désigne la trace
 * dans Tempo et, dans les journaux structurés, la ligne de chaque événement (MDC {@code traceId}, posé par
 * Micrometer Tracing). Sans trace active, l'identifiant de requête de Reactor Netty le remplace. L'en-tête
 * {@code X-Request-ID} fourni par l'appelant n'est JAMAIS repris : n'importe qui le pose (un appelant
 * pouvait donner à ses lignes d'audit l'identifiant d'une autre requête).</p>
 *
 * <p>Ordre {@value #ORDER} : avant la chaîne de sécurité (-100), pour qu'un 401 ou un 403 de la chaîne porte
 * lui aussi l'en-tête. L'observation de la requête, elle, existe déjà : {@code HttpWebHandlerAdapter} la
 * démarre avant tout filtre. L'en-tête est posé au {@code beforeCommit} de la réponse, quel que soit celui
 * qui l'écrit (routeur, gestionnaire d'erreurs, point d'entrée de la sécurité).</p>
 */
@Component
public class RequestIdWebFilter implements WebFilter, Ordered {

    public static final int ORDER = Ordered.HIGHEST_PRECEDENCE + 100;
    public static final String HEADER = "X-Request-Id";
    public static final String ATTRIBUTE = RequestIdWebFilter.class.getName() + ".requestId";

    @Override
    public int getOrder() {
        return ORDER;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        String id = requestId(exchange);
        exchange.getAttributes().put(ATTRIBUTE, id);
        exchange.getResponse().beforeCommit(() -> Mono.fromRunnable(() -> exchange.getResponse().getHeaders().set(HEADER, id)));
        return chain.filter(exchange);
    }

    /**
     * L'identifiant de la requête : celui que ce filtre a posé, sinon le {@code traceId} de son observation,
     * sinon l'identifiant de Reactor Netty. Jamais {@code null}.
     */
    public static String requestId(ServerWebExchange exchange) {
        if (exchange.getAttribute(ATTRIBUTE) instanceof String known) {
            return known;
        }
        String traceId = traceId(exchange);
        return traceId != null ? traceId : exchange.getRequest().getId();
    }

    /** Le {@code traceId} de l'observation HTTP de la requête, ou {@code null} sans trace active. */
    static String traceId(ServerWebExchange exchange) {
        return ServerRequestObservationContext.findCurrent(exchange.getAttributes())
                .map(context -> context.<TracingObservationHandler.TracingContext>get(TracingObservationHandler.TracingContext.class))
                .map(TracingObservationHandler.TracingContext::getSpan)
                .map(Span::context)
                .map(TraceContext::traceId)
                .filter(RequestIdWebFilter::isTraceId)
                .orElse(null);
    }

    /** Un traceId W3C : non vide, pas une suite de zéros (le traceur sans effet rend une chaîne vide). */
    static boolean isTraceId(String value) {
        return value != null && !value.isBlank() && !value.chars().allMatch(c -> c == '0');
    }
}
