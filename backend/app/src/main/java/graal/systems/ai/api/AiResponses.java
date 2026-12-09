package graal.systems.ai.api;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.ai.AiException;
import graal.systems.core.Error;
import graal.systems.core.InternalException;
import graal.systems.rest.RefusalStatus;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Les réponses du contexte {@code ai} : corps JSON, et les erreurs nommées — au format graal
 * ({@code Error}, {@code application/vnd.graal.systems.v1.error+json}) pour l'administration, au format
 * OpenAI ({@code {"error":{…}}}) sous {@code /llm/v1/}, que les clients OpenAI savent lire.
 */
public final class AiResponses {

    public static final MediaType DATA_ERROR = MediaType.parseMediaType("application/vnd.graal.systems.v1.error+json;charset=UTF-8");

    private AiResponses() {
    }

    public static Mono<ServerResponse> ok(Object body) {
        return ServerResponse.ok().contentType(MediaType.APPLICATION_JSON).bodyValue(body);
    }

    public static Mono<ServerResponse> created(String location, Object body) {
        return ServerResponse.status(HttpStatus.CREATED).header(HttpHeaders.LOCATION, location)
                .contentType(MediaType.APPLICATION_JSON).bodyValue(body);
    }

    public static Mono<ServerResponse> noContent() {
        return ServerResponse.noContent().build();
    }

    /** Une {@link AiException} au format graal ; le reste est rendu au gestionnaire unique. */
    public static Mono<ServerResponse> graalError(Throwable e) {
        if (e instanceof AiException ai) {
            Error error = new Error();
            error.setCode(ai.code());
            error.setMessage(ai.getMessage());
            ServerResponse.BodyBuilder builder = ServerResponse.status(ai.status()).contentType(DATA_ERROR);
            if (ai.retryAfterSeconds() != null) {
                builder.header(HttpHeaders.RETRY_AFTER, String.valueOf(ai.retryAfterSeconds()));
            }
            return builder.bodyValue(error);
        }
        return Mono.error(e);
    }

    /** Une erreur au format OpenAI : {@code {"error":{"message","type","code"}}}. */
    public static Mono<ServerResponse> openAiError(ServerRequest request, Throwable e) {
        int status;
        String code;
        String message;
        Long retryAfter = null;
        if (e instanceof AiException ai) {
            status = ai.status();
            code = ai.code();
            message = ai.getMessage();
            retryAfter = ai.retryAfterSeconds();
        } else if (e instanceof InternalException internal && internal.getError() != null
                && RefusalStatus.UNAUTHORIZED.equals(internal.getError().getCode())) {
            status = RefusalStatus.of(internal, request).value();
            code = "permission_denied";
            message = internal.getError().getMessage();
        } else if (e instanceof InternalException internal && internal.getError() != null) {
            status = 400;
            code = internal.getError().getCode();
            message = internal.getError().getMessage();
        } else {
            return Mono.error(e);
        }
        Map<String, Object> error = new LinkedHashMap<>();
        error.put("message", message);
        error.put("type", typeOf(status));
        error.put("param", null);
        error.put("code", code);
        ServerResponse.BodyBuilder builder = ServerResponse.status(status).contentType(MediaType.APPLICATION_JSON);
        if (retryAfter != null) {
            builder.header(HttpHeaders.RETRY_AFTER, String.valueOf(retryAfter));
        }
        return builder.bodyValue(Map.of("error", error));
    }

    static String typeOf(int status) {
        return switch (status) {
            case 401 -> "authentication_error";
            case 403 -> "permission_error";
            case 404 -> "not_found_error";
            case 409 -> "conflict_error";
            case 429 -> "rate_limit_error";
            default -> status >= 500 ? "api_error" : "invalid_request_error";
        };
    }

    static String iso(Instant instant) {
        return instant == null ? null : instant.toString();
    }

    /** Une page JSON : les éléments sous {@code items}, comme les autres listes du contexte. */
    static Map<String, Object> list(List<?> items) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        out.put("total", items.size());
        return out;
    }
}
