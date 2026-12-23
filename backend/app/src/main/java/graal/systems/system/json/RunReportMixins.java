package graal.systems.system.json;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * The run report comes out in snake_case, like the rest of the contract and like the {@code GRAAL_RUN_REPORT}
 * line
 * that the run prints (lot L4): a single vocabulary end to end.
 */
public final class RunReportMixins {

    private RunReportMixins() {
    }

    public abstract static class RunReportMixin {
        @JsonProperty("run_id")
        private String runId;
    }

    public abstract static class InvocationMixin {
        @JsonProperty("exit_code")
        private Integer exitCode;
    }

    public abstract static class StepMixin {
        @JsonProperty("duration_seconds")
        private Double durationSeconds;
        @JsonProperty("rows_affected")
        private Long rowsAffected;
        @JsonProperty("depends_on")
        private java.util.List<String> dependsOn;
    }
}
