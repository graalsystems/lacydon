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

import java.util.List;

/** Une version de modèle (ADR 0042) : champs ajoutés au contrat, tous {@code NON_EMPTY}. */
public abstract class ModelVersionMixin {

    @JsonProperty("model_id")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String modelId;
    @JsonProperty("project_id")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String projectId;
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String source;
    @JsonProperty("run_id")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String runId;
    @JsonProperty("experiment_id")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String experimentId;
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String stage;
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String status;
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private List<String> aliases;

    @JsonIgnore
    abstract boolean isNew();
}
