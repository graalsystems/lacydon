package graal.systems.system.json;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

public abstract class ConnectionTestResultMixin {
    @JsonProperty("latency_ms")
    private long latencyMs;
    @JsonProperty("host_key")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String hostKey;
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String server;
}
