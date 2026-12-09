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
 * Le statut HTTP d'une {@link InternalException} (dette 13, 2026-10-02). Avant, toute
 * {@code InternalException} sortait en 400 — y compris le refus de droit {@code UNAUTHORIZED}, que
 * le contrat, la console et le serveur MCP attendaient en 401/403.
 *
 * <ul>
 *   <li>{@code UNAUTHORIZED} et une requête SANS en-tête {@code Authorization} : <strong>401</strong>,
 *       avec {@code WWW-Authenticate: Bearer} — l'appelant n'est pas authentifié (routes publiques,
 *       relais) ;</li>
 *   <li>{@code UNAUTHORIZED} avec un en-tête {@code Authorization} : <strong>403</strong> — authentifié,
 *       sans le droit. Les routes non publiques exigent l'authentification avant tout handler : un
 *       en-tête présent y veut dire un appelant authentifié ;</li>
 *   <li>tout autre code : <strong>400</strong>, comme avant (validation, paramètres).</li>
 * </ul>
 *
 * <p>Le corps ne change pas ({@code code: UNAUTHORIZED}). Les 404 anti-oracle restent des 404 : ils
 * ne passent pas par ce code d'erreur.</p>
 */
public final class RefusalStatus {

    public static final String UNAUTHORIZED = "UNAUTHORIZED";

    private RefusalStatus() {
    }

    public static HttpStatus of(InternalException exception, ServerRequest request) {
        // Dette 29 : une écriture qui n'a touché aucune ligne porte le *_NOT_FOUND de la ressource ;
        // c'est le 404 que rend déjà le handler quand le find est vide.
        if (exception instanceof graal.systems.core.NothingWrittenException) {
            return HttpStatus.NOT_FOUND;
        }
        // Un service interne injoignable (ADR 0042, le serveur MLflow) : 503, pas une erreur de l'appelant.
        if (exception instanceof graal.systems.core.ServiceUnavailableException) {
            return HttpStatus.SERVICE_UNAVAILABLE;
        }
        // Le coffre de secrets EXTERNE du locataire ne sert pas (ADR 0095) : 502, avec son code nommé.
        if (exception instanceof graal.systems.core.BadGatewayException) {
            return HttpStatus.BAD_GATEWAY;
        }
        // Un débit dépassé (lot KG2c, 2026-11-09) : 429 avec Retry-After.
        if (exception instanceof graal.systems.core.TooManyRequestsException) {
            return HttpStatus.TOO_MANY_REQUESTS;
        }
        // Un refus de politique (garde-fous de calcul d'une politique d'agent, 2026-12-05) : 403 avec son code nommé.
        if (exception instanceof graal.systems.core.ForbiddenException) {
            return HttpStatus.FORBIDDEN;
        }
        // Un refus d'état (lot L2) : trop de runs actifs, run pas terminé.
        if (exception instanceof graal.systems.core.ConflictException) {
            return HttpStatus.CONFLICT;
        }
        if (exception.getError() == null || !UNAUTHORIZED.equals(exception.getError().getCode())) {
            return HttpStatus.BAD_REQUEST;
        }
        return request.headers().firstHeader(HttpHeaders.AUTHORIZATION) == null ? HttpStatus.UNAUTHORIZED : HttpStatus.FORBIDDEN;
    }

    /** Le début de la réponse d'erreur : statut, et {@code WWW-Authenticate} sur un 401. */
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
