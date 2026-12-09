package graal.systems.system.api;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.SessionCell;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.api.common.TenantWebArgumentResolver;
import graal.systems.system.port.SessionManagerInputPort;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static graal.systems.system.api.Constants.DATA_ERROR;

/**
 * Les sessions interactives ({@code /sessions}, tag {@code sessions} du contrat ; ADR 0042 §5). Le
 * contrat est celui du moteur low-code legacy (FastAPI : {@code application/json}, paramètres en
 * requête) ; les additions sont des TYPES DE MÉDIA : {@code session+json} pour lire la session
 * entière, {@code sessioncell+json} pour exécuter une cellule de code.
 */
@Component
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class SessionHandler {

    static final MediaType SESSION = MediaType.parseMediaType("application/vnd.graal.systems.v1.session+json");
    static final MediaType CELL = MediaType.parseMediaType("application/vnd.graal.systems.v1.sessioncell+json");
    static final MediaType RESULT = MediaType.parseMediaType("application/vnd.graal.systems.v1.sessionresult+json");

    private final SessionManagerInputPort sessions;
    private final TenantWebArgumentResolver tenantWebArgumentResolver;
    private final ObjectMapper objectMapper;

    /** {@code GET /sessions?inactive=&expiration_time=} : les sessions lisibles (expiration en minutes, défaut 10). */
    public Mono<ServerResponse> findSessions(ServerRequest request) {
        boolean inactive = request.queryParam("inactive").map(Boolean::parseBoolean).orElse(false);
        int expiration;
        try {
            expiration = request.queryParam("expiration_time").map(Integer::parseInt).orElse(10);
        } catch (NumberFormatException e) {
            return Mono.error(StandardErrorCodes.SESSION_INVALID.wrapAsException("expiration_time must be an integer"));
        }
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant -> this.sessions.findSessions(tenant, inactive, expiration).collectList())
                .flatMap(list -> ServerResponse.ok().contentType(MediaType.APPLICATION_JSON).bodyValue(list));
    }

    /** {@code POST /sessions?workspace_name=&infrastructure_id=&instance_type=[&project_id=&kernel=]}. */
    public Mono<ServerResponse> createSession(ServerRequest request) {
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant -> this.sessions.createSession(tenant,
                        request.queryParam("workspace_name").orElse(null),
                        request.queryParam("infrastructure_id").orElse(null),
                        request.queryParam("instance_type").orElse("Standard_General_G0_v1"),
                        request.queryParam("project_id").orElse(null),
                        request.queryParam("kernel").orElse(null)))
                .flatMap(session -> ServerResponse.ok().contentType(accepts(request, SESSION) ? SESSION : MediaType.APPLICATION_JSON).bodyValue(session));
    }

    private static boolean accepts(ServerRequest request, MediaType type) {
        // Demandé EXPLICITEMENT : `*/*` (curl, navigateurs) garde la réponse du contrat legacy.
        return request.headers().accept().stream().anyMatch(m -> !m.isWildcardType() && !m.isWildcardSubtype() && type.isCompatibleWith(m));
    }

    /**
     * {@code GET /sessions/{id}} : l'état du noyau ({@code "running"}, {@code "starting"}…) en chaîne JSON
     * (le contrat legacy rendait une chaîne), ou la session entière si {@code Accept: …session+json}.
     */
    public Mono<ServerResponse> findSession(ServerRequest request) {
        String id = request.pathVariable("session_id");
        boolean whole = accepts(request, SESSION);
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant -> this.sessions.findSession(tenant, id))
                .flatMap(session -> whole
                        ? ServerResponse.ok().contentType(SESSION).bodyValue(session)
                        : ServerResponse.ok().contentType(MediaType.APPLICATION_JSON).bodyValue(json(session.getStatus())))
                .switchIfEmpty(notFound(id));
    }

    /**
     * {@code POST /sessions/{id}} : une cellule ({@code Content-Type: …sessioncell+json},
     * {@code {"code", "timeout_seconds"}}) ou un DAG low-code ({@code application/json}, le contrat
     * legacy), exécuté dans le noyau. Le corps n'est lu qu'APRÈS le droit d'ouvrir la session.
     */
    public Mono<ServerResponse> runSession(ServerRequest request) {
        String id = request.pathVariable("session_id");
        boolean cell = request.headers().contentType().map(CELL::isCompatibleWith).orElse(false);
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant -> this.sessions.findSession(tenant, id)
                        .flatMap(found -> cell
                                ? request.bodyToMono(SessionCell.class)
                                .switchIfEmpty(Mono.error(() -> StandardErrorCodes.MISSING_PARAMETER.wrapAsException("code")))
                                .flatMap(body -> this.sessions.runCell(tenant, id, body.getCode(), body.getTimeoutSeconds()))
                                : request.bodyToMono(JsonNode.class)
                                .switchIfEmpty(Mono.error(() -> StandardErrorCodes.MISSING_PARAMETER.wrapAsException("dag")))
                                .flatMap(dag -> this.sessions.runDag(tenant, id, this.objectMapper.writeValueAsString(dag)))))
                .flatMap(result -> ServerResponse.ok().contentType(accepts(request, RESULT) ? RESULT : MediaType.APPLICATION_JSON).bodyValue(result))
                .switchIfEmpty(notFound(id));
    }

    /** {@code DELETE /sessions/{id}} : la session ET son espace {@code kernel} ({@code /workspace/delete}). */
    public Mono<ServerResponse> deleteSession(ServerRequest request) {
        String id = request.pathVariable("session_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant -> this.sessions.deleteSession(tenant, id))
                .flatMap(session -> ServerResponse.ok().contentType(MediaType.APPLICATION_JSON)
                        .bodyValue(json("Session " + session.getId() + " has been deleted.")))
                .switchIfEmpty(notFound(id));
    }

    /** Une chaîne JSON, en octets : jamais ré-encodée par un codec. */
    private byte[] json(String value) {
        return this.objectMapper.writeValueAsBytes(value);
    }

    private static Mono<ServerResponse> notFound(String id) {
        return Mono.defer(() -> ServerResponse.status(HttpStatus.NOT_FOUND)
                .contentType(DATA_ERROR)
                .bodyValue(StandardErrorCodes.SESSION_NOT_FOUND.getError(id)));
    }
}
