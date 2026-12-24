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

    /** The contract name (`artifact_uri`), which the console reads; the API returned `artifactUri` (2026-10-10). */
    @JsonProperty("artifact_uri")
    private String artifactUri;

    /** Contract addition (ADR 0042 §2): the graal job and run that created this experiment run. */
    @JsonProperty("job_id")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String jobId;

    @JsonProperty("job_run_id")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String jobRunId;

    @JsonIgnore
    abstract boolean isNew();

}
