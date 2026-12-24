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
import com.fasterxml.jackson.annotation.JsonTypeName;

import java.util.Map;

/** The {@code notebook} type of the contract (ADR 0042 §4). */
@JsonTypeName("notebook")
public abstract class NotebookOptionsMixin {

    @JsonProperty("cell_timeout_seconds")
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private Integer cellTimeoutSeconds;

    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private Map<String, Object> parameters;
}
