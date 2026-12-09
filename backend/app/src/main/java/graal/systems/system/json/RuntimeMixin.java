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

public abstract class RuntimeMixin {

    @JsonProperty("technical_name")
    private String technicalName;

    @JsonProperty("icon_size")
    private int iconSize;

    @JsonIgnore
    private String tenantId;

    // ADR 0097 (2026-10-27) : runtime construit par le locataire. NON_EMPTY : un runtime du catalogue
    // s'écrit comme avant (ADR 0014, ajout rétro-compatible).
    @JsonProperty("project_id")
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_EMPTY)
    private String projectId;

    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_EMPTY)
    private String base;

    @JsonProperty(value = "scope", access = JsonProperty.Access.READ_ONLY)
    abstract String getScope();

    @JsonIgnore
    abstract boolean isNew();

}
