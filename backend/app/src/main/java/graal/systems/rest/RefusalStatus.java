package graal.systems.rest;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.InternalException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;

/**
 * The HTTP status of an {@link InternalException} (debt 13, 2026-10-02). Before, every
 * {@code InternalException} went out as 400 — including the permission refusal {@code UNAUTHORIZED}, which
 * the contract, the console and the MCP server expected as 401/403.
 *
 * <ul>
 *   <li>{@code UNAUTHORIZED} and a request WITHOUT an {@code Authorization} header: <strong>401</strong>,
 *       with {@code WWW-Authenticate: Bearer} — the caller is not authenticated (public routes,
 *       relay);</li>
 *   <li>{@code UNAUTHORIZED} with an {@code Authorization} header: <strong>403</strong> — authenticated,
 *       without the permission. Non-public routes require authentication before any handler: a
 *       header present there means an authenticated caller;</li>
 *   <li>any other code: <strong>400</strong>, as before (validation, parameters).</li>
 * </ul>
 *
 * <p>The body does not change ({@code code: UNAUTHORIZED}). Anti-oracle 404s remain 404s: they
 * do not go through this error code.</p>
 */
public final class RefusalStatus {

    public static final String UNAUTHORIZED = "UNAUTHORIZED";

    private RefusalStatus() {
    }

    public static HttpStatus of(InternalException exception, ServerRequest request) {
        // Debt 29: a write that touched no row carries the resource's *_NOT_FOUND;
        // it is the 404 that the handler already returns when the find is empty.
        if (exception instanceof graal.systems.core.NothingWrittenException) {
            return HttpStatus.NOT_FOUND;
        }
        // An unreachable internal service (ADR 0042, the MLflow server): 503, not a caller error.
        if (exception instanceof graal.systems.core.ServiceUnavailableException) {
            return HttpStatus.SERVICE_UNAVAILABLE;
        }
        // The tenant's EXTERNAL secret vault is not serving (ADR 0095): 502, with its explicit code.
        if (exception instanceof graal.systems.core.BadGatewayException) {
            return HttpStatus.BAD_GATEWAY;
        }
        // A rate limit exceeded (lot KG2c, 2026-11-09): 429 with Retry-After.
        if (exception instanceof graal.systems.core.TooManyRequestsException) {
            return HttpStatus.TOO_MANY_REQUESTS;
        }
        // A policy refusal (compute guardrails of an agent policy, 2026-12-05): 403 with its explicit code.
        if (exception instanceof graal.systems.core.ForbiddenException) {
            return HttpStatus.FORBIDDEN;
        }
        // A state refusal (lot L2): too many active runs, run not finished.
        if (exception instanceof graal.systems.core.ConflictException) {
            return HttpStatus.CONFLICT;
        }
        if (exception.getError() == null || !UNAUTHORIZED.equals(exception.getError().getCode())) {
            return HttpStatus.BAD_REQUEST;
        }
        return request.headers().firstHeader(HttpHeaders.AUTHORIZATION) == null ? HttpStatus.UNAUTHORIZED : HttpStatus.FORBIDDEN;
    }

    /** The start of the error response: status, and {@code WWW-Authenticate} on a 401. */
    public static ServerResponse.BodyBuilder response(InternalException exception, ServerRequest request) {
        HttpStatus status = of(exception, request);
        ServerResponse.BodyBuilder builder = ServerResponse.status(status);
        if (status == HttpStatus.UNAUTHORIZED) {
            builder.header(HttpHeaders.WWW_AUTHENTICATE, "Bearer");
        }
        if (exception instanceof graal.systems.core.ServiceUnavailableException unavailable && unavailable.getRetryAfterSeconds() != null) {
            builder.header(HttpHeaders.RETRY_AFTER, String.valueOf(unavailable.getRetryAfterSeconds()));
        }
        if (exception instanceof graal.systems.core.TooManyRequestsException tooMany) {
            builder.header(HttpHeaders.RETRY_AFTER, String.valueOf(tooMany.getRetryAfterSeconds()));
        }
        return builder;
    }
}
