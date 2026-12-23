// SPDX-License-Identifier: Apache-2.0
package graal.systems.system;

import java.time.Instant;

/**
 * A scheduled occurrence (R2.3, ADR 0018): the row of {@code s_system.job_schedule}.
 *
 * @param jobId        the identifier of the TARGET: a job ({@code kind} = {@value #JOB}) or, since
 *                     2026-10-06, a workflow ({@code kind} = {@value #WORKFLOW})
 * @param cron         the UNIX cron expression ({@code CronSchedule#getCron()}, 5 fields)
 * @param timezone     the {@code ZoneId} identifier in which the expression is evaluated
 * @param nextFireAt   the next occurrence, in UTC
 * @param kind         {@value #JOB} or {@value #WORKFLOW}
 * @param catchUp      the catch-up policy for missed occurrences: {@code none}, {@code last}
 *                     (default) or {@code all} ({@code JobPlanning#fires})
 */
public record PlannedJob(String tenantId, String jobId, String cron, String timezone,
                         String infrastructureId, String deviceId, Instant nextFireAt,
                         String kind, String catchUp) {

    public static final String JOB = "job";
    public static final String WORKFLOW = "workflow";

    /** A JOB occurrence with the default policy ({@code last}) — the shape from before 2026-10-06. */
    public PlannedJob(String tenantId, String jobId, String cron, String timezone,
                      String infrastructureId, String deviceId, Instant nextFireAt) {
        this(tenantId, jobId, cron, timezone, infrastructureId, deviceId, nextFireAt, JOB, "last");
    }

    public PlannedJob {
        kind = kind == null ? JOB : kind;
        catchUp = catchUp == null ? "last" : catchUp;
    }

    public boolean isWorkflow() {
        return WORKFLOW.equals(this.kind);
    }
}
