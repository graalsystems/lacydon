package graal.systems.system.json;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * The registry model (ADR 0042): {@code project_id} is a contract addition, {@code NON_EMPTY}
 * so that the previous JSON remains identical byte for byte.
 */
public abstract class ModelMixin {

    @JsonProperty("project_id")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String projectId;

    @JsonIgnore
    abstract boolean isNew();
}
