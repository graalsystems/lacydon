package graal.systems.code.api;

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

    MediaType DATA_COSTS = MediaType.parseMediaType("application/vnd.graal.systems.v1.costs+json;charset=UTF-8");
    MediaType DATA_INVOICE = MediaType.parseMediaType("application/vnd.graal.systems.v1.invoice+json;charset=UTF-8");
    MediaType DATA_BLOBMETADATA = MediaType.parseMediaType("application/vnd.graal.systems.v1.blobmetadata+json;charset=UTF-8");
    MediaType DATA_PAYMENT_METHOD = MediaType.parseMediaType("application/vnd.graal.systems.v1.paymentmethod+json;charset=UTF-8");
    MediaType DATA_PRICE = MediaType.parseMediaType("application/vnd.graal.systems.v1.price+json;charset=UTF-8");
    MediaType DATA_SUBSCRIPTION = MediaType.parseMediaType("application/vnd.graal.systems.v1.subscription+json;charset=UTF-8");
    MediaType DATA_USAGE = MediaType.parseMediaType("application/vnd.graal.systems.v1.usage+json;charset=UTF-8");
    MediaType DATA_ERROR = MediaType.parseMediaType("application/vnd.graal.systems.v1.error+json;charset=UTF-8");
    MediaType DATA_PATCH = MediaType.parseMediaType("application/json-patch+json;charset=UTF-8");

}
