package graal.systems.billing.api;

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

import graal.systems.core.SharedErrorCodes;
import org.springframework.web.reactive.function.server.ServerRequest;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Optional;

/** Un paramètre de requête ISO-8601 ; illisible → 400 WRONG_TYPE_PARAMETER, plus une DateTimeParseException en 500. */
final class Instants {

    private Instants() {
    }

    static Optional<Instant> param(ServerRequest request, String name) {
        return request.queryParam(name).map(value -> {
            try {
                return Instant.parse(value);
            } catch (DateTimeParseException e) {
                throw SharedErrorCodes.WRONG_TYPE_PARAMETER.wrapAsException(name, "an ISO-8601 instant", value);
            }
        });
    }
}
