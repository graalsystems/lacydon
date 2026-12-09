package graal.systems.firewall.api;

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
    MediaType DATA_PATCH = MediaType.parseMediaType("application/json-patch+json;charset=UTF-8");

    MediaType DATA_INFRASTRUCTURE = MediaType.parseMediaType("application/vnd.graal.systems.v1.infrastructure+json;charset=UTF-8");
    MediaType DATA_COSTS = MediaType.parseMediaType("application/vnd.graal.systems.v1.costs+json;charset=UTF-8");
    MediaType DATA_JOBSTATS = MediaType.parseMediaType("application/vnd.graal.systems.v1.stats+json;charset=UTF-8");
    MediaType DATA_LOG = MediaType.parseMediaType("application/vnd.graal.systems.v1.log+json;charset=UTF-8");
    MediaType DATA_ERROR = MediaType.parseMediaType("application/vnd.graal.systems.v1.error+json;charset=UTF-8");
    MediaType DATA_JOB = MediaType.parseMediaType("application/vnd.graal.systems.v1.job+json;charset=UTF-8");
    MediaType DATA_DOCUMENT = MediaType.parseMediaType("application/vnd.graal.systems.v1.document+json;charset=UTF-8");
    MediaType DATA_RUN = MediaType.parseMediaType("application/vnd.graal.systems.v1.run+json;charset=UTF-8");
    MediaType DATA_RUN_WITH_JOB = MediaType.parseMediaType("application/vnd.graal.systems.v1.run-with-job+json;charset=UTF-8");
    MediaType DATA_BRIDGE = MediaType.parseMediaType("application/vnd.graal.systems.v1.bridge+json;charset=UTF-8");
    MediaType DATA_EVENT = MediaType.parseMediaType("application/vnd.graal.systems.v1.event+json;charset=UTF-8");
    MediaType DATA_RUNTIME = MediaType.parseMediaType("application/vnd.graal.systems.v1.runtime+json;charset=UTF-8");
    MediaType DATA_RUNTIMEVERSION = MediaType.parseMediaType("application/vnd.graal.systems.v1.runtimeversion+json;charset=UTF-8");
    MediaType DATA_DEPENDENCIES = MediaType.parseMediaType("application/vnd.graal.systems.v1.dependency+json;charset=UTF-8");
    MediaType DATA_FIREWALL_RULE = MediaType.parseMediaType("application/vnd.graal.systems.v1.firewall.rule+json;charset=UTF-8");
    MediaType DATA_AUTHENTICATION = MediaType.parseMediaType("application/vnd.graal.systems.v1.auth+json;charset=UTF-8");
    MediaType DATA_PROJECT = MediaType.parseMediaType("application/vnd.graal.systems.v1.project+json;charset=UTF-8");
    MediaType DATA_BLOBMETADATA = MediaType.parseMediaType("application/vnd.graal.systems.v1.blobmetadata+json;charset=UTF-8");
    MediaType DATA_RESULT = MediaType.parseMediaType("application/vnd.graal.systems.v1.result+json;charset=UTF-8");
    MediaType DATA_SEARCH_HISTORY = MediaType.parseMediaType("application/vnd.graal.systems.v1.searchhistory+json;charset=UTF-8");
    MediaType DATA_SECRET = MediaType.parseMediaType("application/vnd.graal.systems.v1.secret+json;charset=UTF-8");
    MediaType DATA_ENV = MediaType.parseMediaType("application/vnd.graal.systems.v1.env+json;charset=UTF-8");
    MediaType DATA_CAPACITY = MediaType.parseMediaType("application/vnd.graal.systems.v1.capacity+json;charset=UTF-8");
    MediaType DATA_ACTION = MediaType.parseMediaType("application/vnd.graal.systems.v1.action+json;charset=UTF-8");
    MediaType DATA_BUILD= MediaType.parseMediaType("application/vnd.graal.systems.v1.build+json;charset=UTF-8");
    MediaType DATA_QUOTA = MediaType.parseMediaType("application/vnd.graal.systems.v1.quota+json;charset=UTF-8");

}
