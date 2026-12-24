package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Metadata;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The NAMED reason for a run's failure, readable on the run itself (#1048, 2026-12-09): {@code metadata.failure} of
 * {@code GET /jobs/{id}/runs/{id}}, copied by {@code EventManager} from the {@code failed} event that ends the run
 * (the event's {@code reason} metadata, and its message). Before, the reason only lived in the timeline (Kerberos,
 * device) or nowhere (Job deadline exceeded: "Oops...") — an agent could not tell "cut at the maximum duration"
 * from a failure of its code.
 *
 * <p>Shape: {@code {"reason": "DEADLINE_EXCEEDED", "message": "…", "max_duration_seconds": 120}}; {@code
 * max_duration_seconds} only for {@link #DEADLINE_EXCEEDED}. The reasons: {@link #DEADLINE_EXCEEDED}, the Kerberos
 * codes ({@link KerberosFailures#CODES}), those of a device ({@code RUN_REJECTED}, {@code RUN_EXPIRED},
 * {@code DEVICE_REVOKED}). Absent: no named reason (the run's code failed, non-zero exit…).</p>
 *
 * <p>Written by the server only: neither set at creation nor changed by a {@code PATCH} of the run
 * ({@code JobManager}).</p>
 */
public final class RunFailures {

    /** The key, in the run metadata. */
    public static final String RUN_METADATA = "failure";
    /** The key of the reason, in the metadata of the {@code failed} event and in {@link #RUN_METADATA}. */
    public static final String REASON = "reason";
    /** The maximum duration that applied (seconds), in the event and in {@link #RUN_METADATA}. */
    public static final String MAX_DURATION_SECONDS = "max_duration_seconds";
    /**
     * The run was cut at its maximum duration: the {@code activeDeadlineSeconds} of its Job, that is the job's
     * {@code timeout_seconds}, or, if shorter, the {@code max_run_duration_seconds} of the policy of the agent that
     * launched it.
     */
    public static final String DEADLINE_EXCEEDED = "DEADLINE_EXCEEDED";

    /** Bound of the message copied onto the run. */
    static final int MAX_MESSAGE = 1000;

    private RunFailures() {
    }

    /** The message of the {@code failed} event of a run cut at its maximum duration ({@code null}: duration not read). */
    public static String deadlineMessage(Long maxDurationSeconds) {
        return "Run stopped: it reached its maximum duration"
                + (maxDurationSeconds == null ? "" : " of " + maxDurationSeconds + " s")
                + " (" + DEADLINE_EXCEEDED + "). The limit is the job timeout, or the max_run_duration_seconds of the"
                + " policy of the agent that launched it when shorter.";
    }

    /**
     * Copies the named reason of a {@code failed} event into the run metadata ({@link #RUN_METADATA}); nothing
     * if the event carries none. Visible for {@code EventManager} and its tests.
     */
    public static void copy(Event event, JobRun run) {
        if (event == null || run == null || !"failed".equalsIgnoreCase(event.getType()) || event.getMetadata() == null) {
            return;
        }
        Object reason = event.getMetadata().any().get(REASON);
        if (!(reason instanceof String code) || code.isBlank()) {
            return;
        }
        Map<String, Object> failure = new LinkedHashMap<>();
        failure.put(REASON, code);
        String message = event.getMessage();
        if (message != null && !message.isBlank()) {
            failure.put("message", message.length() > MAX_MESSAGE ? message.substring(0, MAX_MESSAGE) + "…" : message);
        }
        if (event.getMetadata().any().get(MAX_DURATION_SECONDS) instanceof Number n) {
            failure.put(MAX_DURATION_SECONDS, n.longValue());
        }
        if (run.getMetadata() == null) {
            run.setMetadata(new Metadata());
        }
        run.getMetadata().set(RUN_METADATA, failure);
    }
}
