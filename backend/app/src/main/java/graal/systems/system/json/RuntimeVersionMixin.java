package graal.systems.system.json;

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

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;

public abstract class RuntimeVersionMixin {

    @JsonProperty("technical_name")
    private String technicalName;

    // ADR 0097 (2026-10-27). NON_EMPTY : une version du catalogue s'écrit comme avant.
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_EMPTY)
    private java.util.List<graal.systems.system.Dependency> dependencies;

    /** L'image construite, posée par la plateforme : jamais lue dans un corps. */
    @JsonProperty(value = "image", access = JsonProperty.Access.READ_ONLY)
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_EMPTY)
    private String image;

    @JsonProperty(value = "build_id", access = JsonProperty.Access.READ_ONLY)
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_EMPTY)
    private String buildId;

    @JsonIgnore
    abstract boolean isNew();

}
