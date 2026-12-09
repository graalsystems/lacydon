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

public abstract class ExperimentRunMixin {
    @JsonProperty("project_id")
    private String projectId;

    @JsonProperty("experiment_id")
    private String experimentId;

    /** Le nom du contrat (`artifact_uri`), que la console lit ; l'API rendait `artifactUri` (2026-10-10). */
    @JsonProperty("artifact_uri")
    private String artifactUri;

    /** Addition de contrat (ADR 0042 §2) : le job et le run graal qui ont créé ce run d'expérience. */
    @JsonProperty("job_id")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String jobId;

    @JsonProperty("job_run_id")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String jobRunId;

    @JsonIgnore
    abstract boolean isNew();

}
