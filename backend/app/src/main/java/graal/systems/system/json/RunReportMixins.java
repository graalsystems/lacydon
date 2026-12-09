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
 * Le rapport de run sort en snake_case, comme le reste du contrat et comme la ligne {@code GRAAL_RUN_REPORT}
 * que le run imprime (lot L4) : un seul vocabulaire de bout en bout.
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
