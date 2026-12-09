package graal.systems.app.errors;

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

import graal.systems.app.telemetry.RequestContextWebFilter;
import graal.systems.app.telemetry.RequestIdWebFilter;
import graal.systems.core.InternalException;
import graal.systems.core.SharedErrorCodes;
import graal.systems.rest.RefusalStatus;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.web.WebProperties;
import org.springframework.boot.webflux.autoconfigure.error.AbstractErrorWebExceptionHandler;
import org.springframework.boot.webflux.error.ErrorAttributes;
import org.springframework.context.ApplicationContext;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.codec.ServerCodecConfigurer;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.*;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;

import static graal.systems.app.errors.MalformedBodyWebExceptionHandler.DATA_ERROR;

/**
 * LE gestionnaire des {@link InternalException} de graal-api : une seule instance, d'ordre {@code -2},
 * derrière {@code MalformedBodyWebExceptionHandler} (-4) et {@code FeatureDisabledWebExceptionHandler}
 * (-3). Il y en avait huit copies identiques, une par module REST, au paquet près, toutes en
 * {@code @Order(-2)} : une seule servait, sans qu'on sache laquelle (2026-10-02, dette 13).
 * {@code SingleInternalErrorHandlerTest} échoue si une seconde réapparaît.
 *
 * <p>Statut : {@link RefusalStatus} (401/403 pour un refus de droit, 400 sinon).</p>
 */
@Slf4j
@Component
@Order(-2)
public class InternalErrorWebExceptionHandler extends AbstractErrorWebExceptionHandler {

    public InternalErrorWebExceptionHandler(ErrorAttributes errorAttributes, WebProperties webProperties, ApplicationContext applicationContext, ServerCodecConfigurer serverCodecConfigurer) {
        super(errorAttributes, webProperties.getResources(), applicationContext);
        super.setMessageWriters(serverCodecConfigurer.getWriters());
        super.setMessageReaders(serverCodecConfigurer.getReaders());
    }

    @Override
    protected RouterFunction<ServerResponse> getRoutingFunction(final ErrorAttributes errorAttributes) {
        return RouterFunctions.route(RequestPredicates.all(), this::renderErrorResponse);
    }

    private Mono<ServerResponse> renderErrorResponse(final ServerRequest request) {
        Throwable error = getError(request);
        if (error instanceof ResponseStatusException responseStatusException) {
            return Mono.error(responseStatusException);
        }
        if (error instanceof InternalException internalException) {
            // Dette 13 : un refus de droit sort en 401/403 (RefusalStatus), le reste en 400 comme avant.
            // Plus en ERROR « INTERNAL_SERVER_ERROR » : c'est une erreur de l'appelant, pas du serveur.
            RequestContextWebFilter.withMdc(request.exchange(), () ->
                    log.info("{} {} : {}", request.method(), request.path(), internalException.getError() == null ? null : internalException.getError().getCode()));
            return RefusalStatus.response(internalException, request)
                    .contentType(DATA_ERROR)
                    .bodyValue(internalException.getError());
        }
        // Un JSON Patch inapplicable (chemin absent…) est une erreur de l'appelant : 400 nommé, plus un 500
        // (relevé par le balayage des écritures, 2026-10-03 : PATCH /style, /invoices… sortaient en 500).
        for (Throwable t = error; t != null; t = t.getCause() == t ? null : t.getCause()) {
            if (t instanceof com.github.fge.jsonpatch.JsonPatchException patch) {
                return ServerResponse.status(HttpStatus.BAD_REQUEST)
                        .contentType(DATA_ERROR)
                        .bodyValue(SharedErrorCodes.INVALID_PATCH.getError(String.valueOf(patch.getMessage())));
            }
        }
        // Un champ obligatoire absent : 400 qui le NOMME, plus un 500 UNKNOWN (2026-10-05, MissingField).
        java.util.Optional<String> missing = MissingField.of(error);
        if (missing.isPresent()) {
            RequestContextWebFilter.withMdc(request.exchange(), () ->
                    log.warn("{} {} : champ obligatoire absent « {} » ({})", request.method(), request.path(), missing.get(), error.getClass().getSimpleName()));
            return ServerResponse.status(HttpStatus.BAD_REQUEST)
                    .contentType(DATA_ERROR)
                    .bodyValue(SharedErrorCodes.MISSING_PARAMETER.getError(missing.get()));
        }
        java.util.Optional<DatabaseUnavailable.Verdict> database = DatabaseUnavailable.of(error);
        if (database.isPresent()) {
            DatabaseUnavailable.Verdict verdict = database.get();
            RequestContextWebFilter.withMdc(request.exchange(), () ->
                    log.warn("{} {} : {} ({})", request.method(), request.path(), verdict.code().getCode(), verdict.reason()));
            return ServerResponse.status(verdict.status())
                    .header(org.springframework.http.HttpHeaders.RETRY_AFTER, "5")
                    .contentType(DATA_ERROR)
                    .bodyValue(verdict.code().getError(verdict.reason()).withTraceId(RequestIdWebFilter.requestId(request.exchange())));
        }
        // La référence de la requête : la même que l'en-tête X-Request-Id, la trace dans Tempo, les
        // lignes de journal (traceId) et la ligne d'audit (request_id). C'est ce qu'un utilisateur cite.
        return ServerResponse.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .contentType(DATA_ERROR)
                .bodyValue(SharedErrorCodes.UNKNOWN.getError().withTraceId(RequestIdWebFilter.requestId(request.exchange())));
    }

    /**
     * Le journal d'une erreur 5xx (écrit par la classe mère), avec le contexte de la requête dans le MDC :
     * un gestionnaire d'erreurs s'exécute hors de la chaîne des filtres, donc hors du contexte Reactor où
     * {@link RequestContextWebFilter} l'a posé.
     */
    @Override
    protected void logError(ServerRequest request, ServerResponse response, Throwable throwable) {
        RequestContextWebFilter.withMdc(request.exchange(), () -> super.logError(request, response, throwable));
    }
}
