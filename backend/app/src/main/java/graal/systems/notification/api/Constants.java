package graal.systems.notification.api;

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

    MediaType DATA_MESSAGE = MediaType.parseMediaType("application/vnd.graal.systems.v1.message+json;charset=UTF-8");
    MediaType DATA_NOTIFICATION = MediaType.parseMediaType("application/vnd.graal.systems.v1.notification+json;charset=UTF-8");
    MediaType DATA_ERROR = MediaType.parseMediaType("application/vnd.graal.systems.v1.error+json;charset=UTF-8");

}
