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
 * Une mesure d'un run (ADR 0111) : un nom, une valeur numérique, une unité d'une liste fermée, et au plus
 * quatre dimensions. Déclarée par le run ({@code GRAAL_RUN_METRICS}) ou posée par la plateforme
 * ({@code run.duration_seconds}…). Le mot « measure » côté API, parce que {@code metrics} désigne déjà les
 * métriques de ressources (CPU, mémoire) du run.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class RunMeasure {

    private String name;
    private double value;
    private String unit;
    private Map<String, String> dimensions = new LinkedHashMap<>();
    /** Fin du run : c'est la date de la mesure. */
    private Instant at;

    public RunMeasure(String name, double value, String unit, Map<String, String> dimensions) {
        this(name, value, unit, dimensions, null);
    }

    /** Les mesures d'un run, telles que {@code GET /jobs/{id}/runs/{id}/measures} les sert. */
    @Data
    @NoArgsConstructor
    public static class OfRun {
        @JsonProperty("run_id")
        private String runId;
        private List<RunMeasure> measures = new ArrayList<>();
    }

    /** Un point de la série d'une mesure : un par run. */
    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class Point {
        @JsonProperty("run_id")
        private String runId;
        private Instant at;
        private double value;
    }

    /** La série d'une mesure sur un job (au plus {@code RunMeasures.MAX_SERIES} runs, du plus ancien au plus récent). */
    @Data
    @NoArgsConstructor
    public static class Series {
        private String name;
        private String unit;
        private List<Point> points = new ArrayList<>();
    }

    /** Un nom de mesure connu d'un job. */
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

    /** Les noms de mesure d'un job. */
    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class Names {
        private List<Name> names = new ArrayList<>();
    }
}
