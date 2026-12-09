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
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.Map;

public abstract class WorkspaceMixin {

    @JsonProperty("instance_type")
    private String instanceType;
    @JsonProperty("infrastructure_id")
    private String infrastructureId;
    @JsonProperty("device_id")
    private String deviceId;
    @JsonProperty("public_url")
    private String publicUrl;
    /** Addition de contrat (dette 41) : absente du JSON quand l'espace n'est rattaché à aucun projet. */
    @JsonProperty("project_id")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String projectId;

    /** Étiquettes (2026-11-05) : absentes du JSON quand il n'y en a pas, comme avant leur ajout (ADR 0014). */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private Map<String, String> labels;

    @JsonIgnore
    abstract boolean isNew();

}
