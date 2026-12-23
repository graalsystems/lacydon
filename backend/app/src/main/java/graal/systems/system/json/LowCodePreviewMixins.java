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

/** Shapes of the preview in the contract (lot L07): snake_case. */
public final class LowCodePreviewMixins {

    private LowCodePreviewMixins() {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public abstract static class PreviewMixin {
        @JsonProperty("job_id")
        private String jobId;
        @JsonProperty("project_id")
        private String projectId;
        @JsonProperty("task_id")
        private String taskId;
        @JsonProperty("run_id")
        private String runId;
    }

    public abstract static class RequestMixin {
        @JsonProperty("infrastructure_id")
        private String infrastructureId;
    }
}
