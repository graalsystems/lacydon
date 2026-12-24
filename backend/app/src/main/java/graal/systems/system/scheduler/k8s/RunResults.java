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

/**
 * The results that a run publishes in its log, and that the platform stores in the run.
 *
 * <h2>The mechanism</h2>
 * <p>The {@code run.sh} of a type that produces results (dbt: the summary of
 * {@code target/run_results.json} of each command; dask: the JSON value returned by the function)
 * writes, LAST, a {@value #MARKER} line followed by a JSON object. At the end of the Job,
 * {@link RunEventWatcher} re-reads the log tail of the main container ({@code pods/log}, a verb that
 * the {@code graal-scheduler} Role already grants), and puts the object in the metadata of the end
 * event; {@code EventManager} copies it into the run's ({@code results}), readable through
 * {@code GET /jobs/{id}/runs/{id}}.</p>
 *
 * <h2>Why the log, and not a call from the pod to the API</h2>
 * <p>The pod only has the job's identity, which only has {@code Job Reader} (read): giving it write
 * access on its runs to upload an artifact there would be one more permission in a namespace
 * that executes user code (rule 9), and an operation that the contract does not have
 * ({@code POST /runs/self/artifacts} of record §3.6 does not exist). The log is already read by the
 * platform, under its own account.</p>
 *
 * <h2>What it is not</h2>
 * <p>A proof: the run's code writes its log, so it can write that line. The results
 * are those the run DECLARES — the run state (complete/failed), for its part, comes from the Kubernetes Job.
 * Bounds:
 * {@value #MAX_BYTES} bytes, one JSON object, the LAST marked line wins.</p>
 */
@Slf4j
final class RunResults {

    static final String MARKER = "GRAAL_RUN_RESULTS ";
    static final int MAX_BYTES = 65536;
    /** The log tail lines re-read: the marked line is the last one run.sh writes. */
    static final int TAIL_LINES = 400;

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private RunResults() {
    }

    /** The object of the last marked line of the log, if there is one and it is valid. */
    @SuppressWarnings("unchecked")
    static Optional<Map<String, Object>> parse(String journal) {
        if (journal == null || journal.isEmpty()) {
            return Optional.empty();
        }
        String[] lines = journal.split("\r?\n");
        for (int i = lines.length - 1; i >= 0; i--) {
            String line = lines[i];
            int at = line.indexOf(MARKER);
            if (at < 0) {
                continue;
            }
            String json = line.substring(at + MARKER.length()).trim();
            if (json.length() > MAX_BYTES || !json.startsWith("{")) {
                log.warn("Run results ignored: {} bytes, or not a JSON object", json.length());
                return Optional.empty();
            }
            try {
                Object value = MAPPER.readValue(json, Object.class);
                return value instanceof Map<?, ?> map ? Optional.of((Map<String, Object>) map) : Optional.empty();
            } catch (JacksonException e) {
                log.warn("Run results ignored: invalid JSON ({})", e.getOriginalMessage());
                return Optional.empty();
            }
        }
        return Optional.empty();
    }
}
