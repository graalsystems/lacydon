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

/** Shapes of lineage and quality in the contract (lot L07): snake_case, empty fields omitted. */
public final class LineageMixins {

    private LineageMixins() {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public abstract static class DatasetMixin {
        @JsonProperty("last_run_id")
        private String lastRunId;
        @JsonProperty("last_job_id")
        private String lastJobId;
        @JsonProperty("last_project_id")
        private String lastProjectId;
        @JsonProperty("quality_status")
        private String qualityStatus;
        @JsonProperty("last_seen")
        private java.time.Instant lastSeen;
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public abstract static class NodeMixin {
        @JsonProperty("project_id")
        private String projectId;
        @JsonProperty("quality_status")
        private String qualityStatus;
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public abstract static class ColumnEdgeMixin {
        @JsonProperty("from_dataset")
        private String fromDataset;
        @JsonProperty("from_field")
        private String fromField;
        @JsonProperty("to_dataset")
        private String toDataset;
        @JsonProperty("to_field")
        private String toField;
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public abstract static class RunQualityMixin {
        @JsonProperty("run_id")
        private String runId;
        @JsonProperty("job_id")
        private String jobId;
        @JsonProperty("project_id")
        private String projectId;
    }
}
