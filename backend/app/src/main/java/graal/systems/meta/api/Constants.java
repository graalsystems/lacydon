package graal.systems.meta.api;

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

    MediaType DATA_LAYER = MediaType.parseMediaType("application/vnd.graal.systems.v1.layer+json;charset=UTF-8");
    MediaType DATA_DATABASE = MediaType.parseMediaType("application/vnd.graal.systems.v1.database+json;charset=UTF-8");
    MediaType DATA_TABLE = MediaType.parseMediaType("application/vnd.graal.systems.v1.table+json;charset=UTF-8");
    MediaType DATA_FIELD = MediaType.parseMediaType("application/vnd.graal.systems.v1.field+json;charset=UTF-8");
    MediaType DATA_ERROR = MediaType.parseMediaType("application/vnd.graal.systems.v1.error+json;charset=UTF-8");
    MediaType DATA_PATCH = MediaType.parseMediaType("application/json-patch+json;charset=UTF-8");

}
