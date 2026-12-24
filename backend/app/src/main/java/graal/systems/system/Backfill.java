// SPDX-License-Identifier: Apache-2.0
package graal.systems.system;

import lombok.Data;

import java.time.Instant;

/**
 * A backfill (2026-10-06, `feat/planification-rattrapage`): the runs of a cron-scheduled job or
 * workflow, replayed for each occurrence of a PAST interval, each with its logical date
 * ({@link LogicalDate}). Launched little by little by {@code BackfillRunner} ({@code maxParallel} at a time),
 * through the same path as a manually launched run (enrichers, quotas), and cancellable.
 *
 * <p>Statuses: {@value #RUNNING}, {@value #COMPLETE}, {@value #CANCELLED}. The counters are those of
 * its dates: pending, launched, succeeded, failed, cancelled.
 */
@Data
public class Backfill {

    public static final String RUNNING = "running";
    public static final String COMPLETE = "complete";
    public static final String CANCELLED = "cancelled";

    private String id;
    /** {@code job} ou {@code workflow} ({@link PlannedJob#JOB}, {@link PlannedJob#WORKFLOW}). */
    private String kind;
    private String targetId;
    /** Start of the interval, inclusive. */
    private Instant start;
    /** End of the interval, inclusive; never in the future. */
    private Instant end;
    private String infrastructureId;
    private String deviceId;
    private Integer maxParallel;
    private String status;
    private int total;
    private int pending;
    private int launched;
    private int succeeded;
    private int failed;
    private int cancelled;
    private String createdBy;
    private Instant created;
    private Instant updated;
}
