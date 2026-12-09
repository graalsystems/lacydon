package graal.systems.system.api.mlflow;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Un refus du proxy, rendu au FORMAT DE MLFLOW ({@code {"error_code", "message"}}) : c'est le
 * client {@code mlflow} qui le lit. Il en tire son {@code MlflowException} et, pour
 * {@code RESOURCE_DOES_NOT_EXIST}, sa logique « l'experience n'existe pas, je la cree » de
 * {@code set_experiment}.
 *
 * <p>Une ressource d'un AUTRE projet rend {@code RESOURCE_DOES_NOT_EXIST} (404), pas
 * {@code PERMISSION_DENIED} : le proxy ne dit pas a un porteur de jeton qu'un identifiant
 * existe ailleurs. {@code PERMISSION_DENIED} (403) est reserve au projet lui-meme : pas de
 * droit {@code /experiment/...} sur le projet vise par l'URL.</p>
 */
final class MlflowRefusal extends RuntimeException {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final HttpStatus status;
    private final String code;

    private MlflowRefusal(HttpStatus status, String code, String message) {
        super(message, null, false, false);
        this.status = status;
        this.code = code;
    }

    static MlflowRefusal notFound(String message) {
        return new MlflowRefusal(HttpStatus.NOT_FOUND, "RESOURCE_DOES_NOT_EXIST", message);
    }

    static MlflowRefusal denied(String message) {
        return new MlflowRefusal(HttpStatus.FORBIDDEN, "PERMISSION_DENIED", message);
    }

    static MlflowRefusal invalid(String message) {
        return new MlflowRefusal(HttpStatus.BAD_REQUEST, "INVALID_PARAMETER_VALUE", message);
    }

    static MlflowRefusal unavailable(String message) {
        return new MlflowRefusal(HttpStatus.BAD_GATEWAY, "TEMPORARILY_UNAVAILABLE", message);
    }

    HttpStatus status() {
        return this.status;
    }

    String code() {
        return this.code;
    }

    Mono<ServerResponse> toResponse() {
        ObjectNode body = JSON.createObjectNode();
        body.put("error_code", this.code);
        body.put("message", getMessage());
        return ServerResponse.status(this.status)
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(JSON.writeValueAsBytes(body));
    }
}
