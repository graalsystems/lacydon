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

/** Shape of {@code ConnectionBinding} in the contract (ADR 0109): snake_case, empty fields omitted. */
@JsonInclude(JsonInclude.Include.NON_EMPTY)
public abstract class ConnectionBindingMixin {
    @JsonProperty("connection_id")
    private String connectionId;
    @JsonProperty("role")
    private String role;
    @JsonProperty("prefix")
    private String prefix;
}
