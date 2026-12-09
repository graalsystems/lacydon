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
 * Le modèle du registre (ADR 0042) : {@code project_id} est une addition de contrat, {@code NON_EMPTY}
 * pour que le JSON d'avant reste identique octet pour octet.
 */
public abstract class ModelMixin {

    @JsonProperty("project_id")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String projectId;

    @JsonIgnore
    abstract boolean isNew();
}
