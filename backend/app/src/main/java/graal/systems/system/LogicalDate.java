// SPDX-License-Identifier: Apache-2.0
package graal.systems.system;

import graal.systems.core.Metadata;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Optional;

/**
 * The LOGICAL date of a run (2026-10-06, `feat/planification-rattrapage`): the cron occurrence it
 * processes, not the time of its launch. Set by the scheduler (catch-up) and by backfills
 * in the run metadata, under {@value #KEY}; the main container receives it in
 * {@value #ENV} (ISO-8601, UTC), and the steps of a workflow inherit that of the workflow run.
 *
 * <p>Only a value that reads back as an {@link Instant} is rendered: metadata set by
 * hand cannot inject anything into the pod template.
 */
public final class LogicalDate {

    public static final String KEY = "graal.systems/logical-date";
    public static final String ENV = "GRAAL_LOGICAL_DATE";

    private LogicalDate() {
    }

    public static void set(Metadata metadata, Instant logicalDate) {
        metadata.set(KEY, logicalDate.toString());
    }

    public static Optional<String> of(Metadata metadata) {
        if (metadata == null || metadata.any() == null) {
            return Optional.empty();
        }
        Object value = metadata.any().get(KEY);
        if (!(value instanceof String text)) {
            return Optional.empty();
        }
        try {
            return Optional.of(Instant.parse(text).toString());
        } catch (DateTimeParseException e) {
            return Optional.empty();
        }
    }

    public static Optional<String> of(JobRun run) {
        return run == null ? Optional.empty() : of(run.getMetadata());
    }

    public static Optional<String> of(WorkflowRun run) {
        return run == null ? Optional.empty() : of(run.getMetadata());
    }
}
