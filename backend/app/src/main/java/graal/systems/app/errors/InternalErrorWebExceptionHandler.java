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
 * THE handler of graal-api's {@link InternalException}: a single instance, of order {@code -2},
 * behind {@code MalformedBodyWebExceptionHandler} (-4) and {@code FeatureDisabledWebExceptionHandler}
 * (-3). There were eight identical copies of it, one per REST module, differing only in package, all
 * {@code @Order(-2)}: only one served, without anyone knowing which (2026-10-02, debt 13).
 * {@code SingleInternalErrorHandlerTest} fails if a second one reappears.
 *
 * <p>Status: {@link RefusalStatus} (401/403 for a permission refusal, 400 otherwise).</p>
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
            // Debt 13: a permission refusal comes out as 401/403 (RefusalStatus), the rest as 400 as before.
            // No longer logged as ERROR "INTERNAL_SERVER_ERROR": it is a caller error, not a server one.
            RequestContextWebFilter.withMdc(request.exchange(), () ->
                    log.info("{} {}: {}", request.method(), request.path(), internalException.getError() == null ? null : internalException.getError().getCode()));
            return RefusalStatus.response(internalException, request)
                    .contentType(DATA_ERROR)
                    .bodyValue(internalException.getError());
        }
        // An inapplicable JSON Patch (missing path…) is a caller error: explicit 400, no longer a 500
        // (found by the sweep of writes, 2026-10-03: PATCH /style, /invoices… came out as 500).
        for (Throwable t = error; t != null; t = t.getCause() == t ? null : t.getCause()) {
            if (t instanceof com.github.fge.jsonpatch.JsonPatchException patch) {
                return ServerResponse.status(HttpStatus.BAD_REQUEST)
                        .contentType(DATA_ERROR)
                        .bodyValue(SharedErrorCodes.INVALID_PATCH.getError(String.valueOf(patch.getMessage())));
            }
        }
        // A missing mandatory field: a 400 that NAMES it, no longer a 500 UNKNOWN (2026-10-05, MissingField).
        java.util.Optional<String> missing = MissingField.of(error);
        if (missing.isPresent()) {
            RequestContextWebFilter.withMdc(request.exchange(), () ->
                    log.warn("{} {}: required field missing '{}' ({})", request.method(), request.path(), missing.get(), error.getClass().getSimpleName()));
            return ServerResponse.status(HttpStatus.BAD_REQUEST)
                    .contentType(DATA_ERROR)
                    .bodyValue(SharedErrorCodes.MISSING_PARAMETER.getError(missing.get()));
        }
        java.util.Optional<DatabaseUnavailable.Verdict> database = DatabaseUnavailable.of(error);
        if (database.isPresent()) {
            DatabaseUnavailable.Verdict verdict = database.get();
            RequestContextWebFilter.withMdc(request.exchange(), () ->
                    log.warn("{} {}: {} ({})", request.method(), request.path(), verdict.code().getCode(), verdict.reason()));
            return ServerResponse.status(verdict.status())
                    .header(org.springframework.http.HttpHeaders.RETRY_AFTER, "5")
                    .contentType(DATA_ERROR)
                    .bodyValue(verdict.code().getError(verdict.reason()).withTraceId(RequestIdWebFilter.requestId(request.exchange())));
        }
        // The cluster of an infrastructure refused: a 400 that says what is missing there, no longer a 500 UNKNOWN (ClusterRefusal).
        java.util.Optional<ClusterRefusal.Verdict> cluster = ClusterRefusal.of(error);
        if (cluster.isPresent()) {
            RequestContextWebFilter.withMdc(request.exchange(), () ->
                    log.warn("{} {}: refused by the cluster of the infrastructure: {}", request.method(), request.path(), cluster.get().detail()));
            return ServerResponse.status(HttpStatus.BAD_REQUEST)
                    .contentType(DATA_ERROR)
                    .bodyValue(cluster.get().error().withTraceId(RequestIdWebFilter.requestId(request.exchange())));
        }
        // The request reference: the same as the X-Request-Id header, the trace in Tempo, the
        // log lines (traceId) and the audit row (request_id). It is what a user quotes.
        return ServerResponse.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .contentType(DATA_ERROR)
                .bodyValue(SharedErrorCodes.UNKNOWN.getError().withTraceId(RequestIdWebFilter.requestId(request.exchange())));
    }

    /**
     * The log of a 5xx error (written by the parent class), with the request context in the MDC:
     * an error handler runs outside the filter chain, hence outside the Reactor context where
     * {@link RequestContextWebFilter} put it.
     */
    @Override
    protected void logError(ServerRequest request, ServerResponse response, Throwable throwable) {
        RequestContextWebFilter.withMdc(request.exchange(), () -> super.logError(request, response, throwable));
    }
}
