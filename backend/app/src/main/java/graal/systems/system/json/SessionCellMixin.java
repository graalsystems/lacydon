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

/** {@code SessionCell} and {@code SessionResult} in the contract (snake_case). */
public abstract class SessionCellMixin {
    @JsonProperty("timeout_seconds")
    private Integer timeoutSeconds;

    /** Mixin of {@link graal.systems.system.SessionResult}. */
    public abstract static class Result {
        @JsonProperty("execution_count")
        private Integer executionCount;
        @JsonProperty("duration_ms")
        private Long durationMs;
        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        private String code;
    }
}
