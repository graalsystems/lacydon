package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * The rules of run measures (ADR 0111) and the sorting of the points a run declares: an invalid point is
 * IGNORED and counted, never an error — a measure does not make a run fail.
 */
public final class RunMeasures {

    /** The log line: {@code GRAAL_RUN_METRICS {"metrics":[{"name","value","unit","dimensions"}]}}. */
    public static final String MARKER = "GRAAL_RUN_METRICS ";
    /** The key of the parsing result in the run artifacts. */
    public static final String ARTIFACT = "measures";
    public static final int MAX_LINE_BYTES = 64 * 1024;
    public static final int MAX_POINTS = 200;
    public static final int MAX_DIMENSIONS = 4;
    public static final int MAX_DIMENSION_VALUE = 64;
    /** One point per run, at most, in the series of a job. */
    public static final int MAX_SERIES = 500;
    public static final Pattern NAME = Pattern.compile("^[a-z][a-z0-9_.]{0,63}$");
    public static final Pattern DIMENSION_KEY = Pattern.compile("^[a-z][a-z0-9_]{0,31}$");
    public static final Set<String> UNITS = Set.of("count", "rows", "bytes", "seconds", "milliseconds", "percent", "ratio",
            "core_hours", "gib_hours");
    /** Additive units: the points of the same run (different dimensions) are summed in a series. The others are averaged. */
    public static final Set<String> ADDITIVE_UNITS = Set.of("count", "rows", "bytes", "seconds", "milliseconds", "core_hours", "gib_hours");

    /** The names set by the platform for every run, without asking the job for anything. */
    public static final String DURATION = "run.duration_seconds";
    public static final String QUEUE = "run.queue_seconds";
    public static final String CPU = "run.cpu_core_hours";
    public static final String MEMORY = "run.memory_gib_hours";

    private RunMeasures() {
    }

    /** What a run declared: the valid points (deduplicated by name and dimensions) and the number ignored. */
    public record Declared(List<RunMeasure> points, int ignored) {
    }

    /** Accumulator of a log: several lines add up, bounded to {@value #MAX_POINTS} points. */
    public static final class Collector {
        private final Map<String, RunMeasure> points = new LinkedHashMap<>();
        private int ignored;

        /** A whole unusable line (too long, invalid JSON, not an object). */
        public void ignoreLine() {
            this.ignored++;
        }

        /** The points of ONE line ({@code metrics}: raw array); what is not an array counts as one ignored. */
        public void add(Object metrics) {
            if (!(metrics instanceof List<?> list)) {
                this.ignored++;
                return;
            }
            for (Object raw : list) {
                RunMeasure point = point(raw);
                if (point == null) {
                    this.ignored++;
                    continue;
                }
                String key = point.getName() + point.getDimensions();
                // the last point with the same name and dimensions wins; the bound counts distinct points
                if (!this.points.containsKey(key) && this.points.size() >= MAX_POINTS) {
                    this.ignored++;
                    continue;
                }
                this.points.put(key, point);
            }
        }

        public boolean isEmpty() {
            return this.points.isEmpty() && this.ignored == 0;
        }

        public Declared result() {
            return new Declared(new ArrayList<>(this.points.values()), this.ignored);
        }
    }

    /** The validated point, or {@code null}. */
    public static RunMeasure point(Object raw) {
        if (!(raw instanceof Map<?, ?> map)) {
            return null;
        }
        Object name = map.get("name");
        Object value = map.get("value");
        Object unit = map.get("unit");
        if (!(name instanceof String n) || !NAME.matcher(n).matches()
                || !(value instanceof Number number) || !Double.isFinite(number.doubleValue())
                || !(unit instanceof String u) || !UNITS.contains(u)) {
            return null;
        }
        Map<String, String> dimensions = new TreeMap<>();
        Object declared = map.get("dimensions");
        if (declared != null) {
            if (!(declared instanceof Map<?, ?> dims) || dims.size() > MAX_DIMENSIONS) {
                return null;
            }
            for (Map.Entry<?, ?> e : dims.entrySet()) {
                if (!(e.getKey() instanceof String k) || !DIMENSION_KEY.matcher(k).matches()
                        || !(e.getValue() instanceof String || e.getValue() instanceof Number || e.getValue() instanceof Boolean)) {
                    return null;
                }
                String v = String.valueOf(e.getValue());
                if (v.isEmpty() || v.length() > MAX_DIMENSION_VALUE) {
                    return null;
                }
                dimensions.put(k, v);
            }
        }
        // canonical key order: two emitters that do not order them the same way are talking about the same point
        return new RunMeasure(n, number.doubleValue(), u, new LinkedHashMap<>(dimensions));
    }
}
