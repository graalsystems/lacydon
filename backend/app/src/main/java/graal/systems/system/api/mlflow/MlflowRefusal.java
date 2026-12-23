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
 * A refusal from the proxy, returned in MLFLOW'S FORMAT ({@code {"error_code", "message"}}): it is the
 * {@code mlflow} client that reads it. It derives its {@code MlflowException} from it and, for
 * {@code RESOURCE_DOES_NOT_EXIST}, its "the experiment does not exist, I create it" logic of
 * {@code set_experiment}.
 *
 * <p>A resource of ANOTHER project returns {@code RESOURCE_DOES_NOT_EXIST} (404), not
 * {@code PERMISSION_DENIED}: the proxy does not tell a token bearer that an identifier
 * exists elsewhere. {@code PERMISSION_DENIED} (403) is reserved for the project itself: no
 * {@code /experiment/...} permission on the project targeted by the URL.</p>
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
