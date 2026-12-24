package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import lombok.extern.slf4j.Slf4j;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * The execution report that a run prints in its log (lot L4, ADR 0083 §4): the {@value #MARKER} line,
 * re-read by {@link RunEventWatcher} at the end of the Job like {@link RunResults} and {@link RunArtifacts} —
 * same reason (the pod has neither Secret nor write access to graal-api; the log is read by the platform under
 * its own account). Any runtime can emit it, a custom image included; the format is
 * that of {@link graal.systems.system.RunReport}. Content DECLARED by the run. The LAST marked line
 * wins; limited to {@value #MAX_BYTES} bytes.
 */
@Slf4j
final class RunReports {

    static final String MARKER = "GRAAL_RUN_REPORT ";
    static final int MAX_BYTES = 1_048_576;

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private RunReports() {
    }

    /** The object of the last marked line, if there is one and it is valid. */
    @SuppressWarnings("unchecked")
    static Optional<Map<String, Object>> parse(String journal) {
        if (journal == null || journal.isEmpty() || !journal.contains(MARKER)) {
            return Optional.empty();
        }
        String[] lines = journal.split("\r?\n");
        for (int i = lines.length - 1; i >= 0; i--) {
            int at = lines[i].indexOf(MARKER);
            if (at < 0) {
                continue;
            }
            String json = lines[i].substring(at + MARKER.length()).trim();
            if (json.length() > MAX_BYTES || !json.startsWith("{")) {
                log.warn("Run report ignored: {} bytes, or not a JSON object", json.length());
                return Optional.empty();
            }
            try {
                Object value = MAPPER.readValue(json, Object.class);
                return value instanceof Map<?, ?> map ? Optional.of((Map<String, Object>) map) : Optional.empty();
            } catch (JacksonException e) {
                log.warn("Run report ignored: invalid JSON ({})", e.getOriginalMessage());
                return Optional.empty();
            }
        }
        return Optional.empty();
    }

    /** The log without the (large) report line: it is retained separately, it does not have to eat into the log cap. */
    static String strip(String journal) {
        if (journal == null || !journal.contains(MARKER)) {
            return journal;
        }
        return journal.lines().filter(l -> !l.contains(MARKER)).collect(Collectors.joining("\n"));
    }
}
