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

public abstract class ConnectionInspectionMixin {
    @JsonProperty("elapsed_ms")
    private long elapsedMs;
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String object;
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String format;
}
