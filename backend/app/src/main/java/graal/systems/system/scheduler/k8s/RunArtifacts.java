package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.RunMeasures;
import graal.systems.system.port.LineageManagerInputPort;
import lombok.extern.slf4j.Slf4j;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The artifacts that a run prints in its log (lot L07, ADR 0072; low-code, dbt, or any image), re-read by
 * {@link RunEventWatcher} at the end of the Job, like {@link RunResults}:
 * <ul>
 *   <li>{@value #LINEAGE}: an OpenLineage {@code RunEvent} (lineage, columns included) — ALL
 *       lines, {@value #MAX_EVENTS} at most;</li>
 *   <li>{@value #QUALITY}: the report of the quality checks — the LAST line;</li>
 *   <li>{@value #PREVIEW}: the preview of a step — the LAST line;</li>
 *   <li>{@code GRAAL_RUN_METRICS}: the run's measures (ADR 0111, {@link RunMeasures}) — ALL lines
 *       add up, 200 points at most, 64 KiB per line;</li>
 *   <li>{@value #PROBE}: the result of the probe of a connection test ({@code ConnectionTestRuns}) — the
 *       LAST line; cleaned by {@code EventManager}, stored for the run of a test only.</li>
 * </ul>
 * <p>Same reason as for results: the pod has no write access to graal-api, and the
 * log is already read by the platform under its own account. These are facts DECLARED by the run:
 * the run's identity comes from the platform. Each object is limited to {@value #MAX_BYTES} bytes; an
 * unreadable line is ignored (logged), never an error for the end of the run.</p>
 */
@Slf4j
final class RunArtifacts {

    static final String LINEAGE = "GRAAL_OPENLINEAGE ";
    static final String QUALITY = "GRAAL_QUALITY_REPORT ";
    static final String PREVIEW = "GRAAL_PREVIEW ";
    /** The result of the probe of a connection test (ADR 0071, addendum of 2026-11-04). */
    static final String PROBE = "GRAAL_PROBE ";
    static final int MAX_BYTES = 1_048_576;
    /**
     * 500 since 2026-11-04 (20 before): a dbt run emits one event per model, snapshot and tested dataset
     * ({@code dbt_openlineage.py}, which stops at 400). Also limited in bytes, all events together.
     */
    static final int MAX_EVENTS = 500;
    static final int MAX_TOTAL_BYTES = 16 * 1_048_576;
    /** Log tail lines re-read: marked lines are printed when the script exits. */
    static final int TAIL_LINES = 2000;

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private RunArtifacts() {
    }

    /** The artifacts found, under the keys of {@link LineageManagerInputPort}; empty if none. */
    static Map<String, Object> parse(String journal) {
        Map<String, Object> artifacts = new LinkedHashMap<>();
        if (journal == null || journal.isEmpty()) {
            return artifacts;
        }
        List<Object> events = new ArrayList<>();
        long eventBytes = 0;
        Map<String, Object> quality = null;
        Map<String, Object> preview = null;
        Map<String, Object> probe = null;
        RunMeasures.Collector measures = new RunMeasures.Collector();
        for (String line : journal.split("\r?\n")) {
            if (line.contains(RunMeasures.MARKER)) {
                measure(line, measures);
                continue;
            }
            if (line.contains(LINEAGE)) {
                // a lineage line is never read as anything else, even beyond the limits
                if (events.size() < MAX_EVENTS && eventBytes + line.length() <= MAX_TOTAL_BYTES) {
                    Map<String, Object> lineage = object(line, LINEAGE);
                    if (lineage != null) {
                        events.add(lineage);
                        eventBytes += line.length();
                    }
                }
                continue;
            }
            Map<String, Object> q = object(line, QUALITY);
            if (q != null) {
                quality = q;
                continue;
            }
            Map<String, Object> p = object(line, PREVIEW);
            if (p != null) {
                preview = p;
                continue;
            }
            Map<String, Object> pr = object(line, PROBE);
            if (pr != null) {
                probe = pr;
            }
        }
        if (!events.isEmpty()) {
            artifacts.put(LineageManagerInputPort.OPENLINEAGE, events);
        }
        if (quality != null) {
            artifacts.put(LineageManagerInputPort.QUALITY, quality);
        }
        if (preview != null) {
            artifacts.put(LineageManagerInputPort.PREVIEW, preview);
        }
        if (!measures.isEmpty()) {
            artifacts.put(RunMeasures.ARTIFACT, measures.result());
        }
        if (probe != null) {
            artifacts.put(graal.systems.system.ConnectionTestRuns.ARTIFACT, probe);
        }
        return artifacts;
    }

    /** A {@code GRAAL_RUN_METRICS} line (ADR 0111): 64 KiB at most; unreadable or too long, it is counted as ignored. */
    private static void measure(String line, RunMeasures.Collector measures) {
        String json = line.substring(line.indexOf(RunMeasures.MARKER) + RunMeasures.MARKER.length()).trim();
        if (json.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > RunMeasures.MAX_LINE_BYTES || !json.startsWith("{")) {
            log.warn("Run measurements ignored: line longer than {} bytes, or not a JSON object", RunMeasures.MAX_LINE_BYTES);
            measures.ignoreLine();
            return;
        }
        try {
            Object value = MAPPER.readValue(json, Object.class);
            if (value instanceof Map<?, ?> map) {
                measures.add(map.get("metrics"));
            } else {
                measures.ignoreLine();
            }
        } catch (JacksonException e) {
            log.warn("Run measurements ignored: invalid JSON ({})", e.getOriginalMessage());
            measures.ignoreLine();
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> object(String line, String marker) {
        int at = line.indexOf(marker);
        if (at < 0) {
            return null;
        }
        String json = line.substring(at + marker.length()).trim();
        if (json.length() > MAX_BYTES || !json.startsWith("{")) {
            log.warn("Run artifact ignored ({}): {} bytes, or not a JSON object", marker.trim(), json.length());
            return null;
        }
        try {
            Object value = MAPPER.readValue(json, Object.class);
            return value instanceof Map<?, ?> map ? (Map<String, Object>) map : null;
        } catch (JacksonException e) {
            log.warn("Run artifact ignored ({}): invalid JSON ({})", marker.trim(), e.getOriginalMessage());
            return null;
        }
    }

    /**
     * The RETAINED log tail (lot L3) without the {@value #LINEAGE} lines: they are stored in the run's
     * lineage, and those of a dbt run (one per model) would push the log itself out of the retained 1 MiB.
     */
    static String stripLineage(String journal) {
        if (journal == null || !journal.contains(LINEAGE)) {
            return journal;
        }
        return journal.lines().filter(l -> !l.contains(LINEAGE)).collect(java.util.stream.Collectors.joining("\n"));
    }
}
