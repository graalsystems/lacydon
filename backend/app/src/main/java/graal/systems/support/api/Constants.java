package graal.systems.support.api;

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

import org.springframework.http.MediaType;

public interface Constants {

    String API = "/api";
    String V1 = API + "/v1";

    MediaType DATA_TICKET = MediaType.parseMediaType("application/vnd.graal.systems.v1.ticket+json;charset=UTF-8");
    MediaType DATA_ACTION = MediaType.parseMediaType("application/vnd.graal.systems.v1.action+json;charset=UTF-8");

    MediaType DATA_ERROR = MediaType.parseMediaType("application/vnd.graal.systems.v1.error+json;charset=UTF-8");

    MediaType DATA_PATCH = MediaType.parseMediaType("application/json-patch+json;charset=UTF-8");

}
