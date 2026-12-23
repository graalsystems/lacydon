package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A measure of a run (ADR 0111): a name, a numeric value, a unit from a closed list, and at most
 * four dimensions. Declared by the run ({@code GRAAL_RUN_METRICS}) or set by the platform
 * ({@code run.duration_seconds}…). The word "measure" on the API side, because {@code metrics} already
 * designates the
 * resource metrics (CPU, memory) of the run.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class RunMeasure {

    private String name;
    private double value;
    private String unit;
    private Map<String, String> dimensions = new LinkedHashMap<>();
    /** End of the run: it is the date of the measure. */
    private Instant at;

    public RunMeasure(String name, double value, String unit, Map<String, String> dimensions) {
        this(name, value, unit, dimensions, null);
    }

    /** The measures of a run, as served by {@code GET /jobs/{id}/runs/{id}/measures}. */
    @Data
    @NoArgsConstructor
    public static class OfRun {
        @JsonProperty("run_id")
        private String runId;
        private List<RunMeasure> measures = new ArrayList<>();
    }

    /** A point of the series of a measure: one per run. */
    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class Point {
        @JsonProperty("run_id")
        private String runId;
        private Instant at;
        private double value;
    }

    /** The series of a measure on a job (at most {@code RunMeasures.MAX_SERIES} runs, oldest to most recent). */
    @Data
    @NoArgsConstructor
    public static class Series {
        private String name;
        private String unit;
        private List<Point> points = new ArrayList<>();
    }

    /** A measure name known for a job. */
    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class Name {
        private String name;
        private String unit;
        @JsonProperty("last_at")
        private Instant lastAt;
        private long runs;
    }

    /** The measure names of a job. */
    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class Names {
        private List<Name> names = new ArrayList<>();
    }
}
