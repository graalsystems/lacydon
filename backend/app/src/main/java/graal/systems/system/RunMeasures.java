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
 * Les règles des mesures de run (ADR 0111) et le tri des points qu'un run déclare : un point invalide est
 * IGNORÉ et compté, jamais une erreur — une mesure ne fait pas échouer un run.
 */
public final class RunMeasures {

    /** La ligne du journal : {@code GRAAL_RUN_METRICS {"metrics":[{"name","value","unit","dimensions"}]}}. */
    public static final String MARKER = "GRAAL_RUN_METRICS ";
    /** La clé du résultat de l'analyse dans les artefacts du run. */
    public static final String ARTIFACT = "measures";
    public static final int MAX_LINE_BYTES = 64 * 1024;
    public static final int MAX_POINTS = 200;
    public static final int MAX_DIMENSIONS = 4;
    public static final int MAX_DIMENSION_VALUE = 64;
    /** Un point par run, au plus, dans la série d'un job. */
    public static final int MAX_SERIES = 500;
    public static final Pattern NAME = Pattern.compile("^[a-z][a-z0-9_.]{0,63}$");
    public static final Pattern DIMENSION_KEY = Pattern.compile("^[a-z][a-z0-9_]{0,31}$");
    public static final Set<String> UNITS = Set.of("count", "rows", "bytes", "seconds", "milliseconds", "percent", "ratio",
            "core_hours", "gib_hours");
    /** Unités additives : les points d'un même run (dimensions différentes) se somment dans une série. Les autres se moyennent. */
    public static final Set<String> ADDITIVE_UNITS = Set.of("count", "rows", "bytes", "seconds", "milliseconds", "core_hours", "gib_hours");

    /** Les noms posés par la plateforme pour tout run, sans rien demander au job. */
    public static final String DURATION = "run.duration_seconds";
    public static final String QUEUE = "run.queue_seconds";
    public static final String CPU = "run.cpu_core_hours";
    public static final String MEMORY = "run.memory_gib_hours";

    private RunMeasures() {
    }

    /** Ce qu'un run a déclaré : les points valides (dédoublonnés par nom et dimensions) et le nombre d'ignorés. */
    public record Declared(List<RunMeasure> points, int ignored) {
    }

    /** Accumulateur d'un journal : plusieurs lignes s'additionnent, bornées à {@value #MAX_POINTS} points. */
    public static final class Collector {
        private final Map<String, RunMeasure> points = new LinkedHashMap<>();
        private int ignored;

        /** Une ligne entière inutilisable (trop longue, JSON invalide, pas un objet). */
        public void ignoreLine() {
            this.ignored++;
        }

        /** Les points d'UNE ligne ({@code metrics} : tableau brut) ; ce qui n'est pas un tableau compte pour un ignoré. */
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
                // le dernier point de même nom et mêmes dimensions l'emporte ; la borne compte les points distincts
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

    /** Le point valide, ou {@code null}. */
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
        // ordre canonique des clés : deux émetteurs qui ne les rangent pas pareil parlent du même point
        return new RunMeasure(n, number.doubleValue(), u, new LinkedHashMap<>(dimensions));
    }
}
