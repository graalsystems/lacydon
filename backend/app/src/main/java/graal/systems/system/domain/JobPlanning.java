// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.domain;

import com.cronutils.model.time.ExecutionTime;
import graal.systems.system.CronSchedule;
import graal.systems.system.Crons;
import graal.systems.system.Job;
import graal.systems.system.PlannedJob;
import graal.systems.system.Schedule;
import graal.systems.system.Workflow;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/**
 * Computes the due times of a scheduled job or workflow (R2.3, ADR 0018), without state and without
 * an implicit clock.
 *
 * <p><b>The next due time</b> is always the first one STRICTLY after the given instant: after an
 * outage, it is recomputed from now.
 *
 * <p><b>Backfill</b> (2026-10-06, `feat/planification-rattrapage`): when the reserved due time is
 * late (graal-api stopped, leader lost, scheduler late), {@link #fires} says which missed
 * occurrences yield a run, according to the schedule's policy:
 * <ul>
 *   <li>{@value #NONE}: only an occurrence ON TIME (less than {@code grace} late) — the
 *       missed ones are lost;</li>
 *   <li>{@value #LAST} (default): the most recent missed occurrence, if it is within the window — a
 *       one-night outage on an "every minute" job yields ONE run, not 600;</li>
 *   <li>{@value #ALL}: every missed occurrence within the window, capped at {@code max} (the most
 *       recent ones).</li>
 * </ul>
 * Beyond the window ({@code graal.system.planner.catch-up-window}, 24 h by default), nothing is
 * backfilled. Each run receives its LOGICAL date (the occurrence), not the time it was launched.
 */
public final class JobPlanning {

    public static final String NONE = "none";
    public static final String LAST = "last";
    public static final String ALL = "all";
    public static final Set<String> POLICIES = Set.of(NONE, LAST, ALL);

    private JobPlanning() {
    }

    /** The next due time strictly after {@code after}, or empty if the expression has none left. */
    public static Optional<Instant> nextFire(String cron, String timezone, Instant after) {
        ZoneId zone = ZoneId.of(timezone);
        return ExecutionTime.forCron(Crons.parse(cron))
                .nextExecution(ZonedDateTime.ofInstant(after, zone))
                .map(ZonedDateTime::toInstant);
    }

    /** The next due time of an already scheduled row. */
    public static Optional<Instant> nextFire(PlannedJob planned, Instant after) {
        return nextFire(planned.cron(), planned.timezone(), after);
    }

    /**
     * The occurrences of {@code cron} in {@code [from, to]} (bounds included), in order, at most
     * {@code limit + 1}: the caller thus knows whether there are more than {@code limit}.
     */
    public static List<Instant> occurrences(String cron, String timezone, Instant from, Instant to, int limit) {
        List<Instant> found = new ArrayList<>();
        Instant cursor = from.minusNanos(1);
        while (found.size() <= limit) {
            Optional<Instant> next = nextFire(cron, timezone, cursor);
            if (next.isEmpty() || next.get().isAfter(to)) {
                break;
            }
            found.add(next.get());
            cursor = next.get();
        }
        return found;
    }

    /**
     * The logical dates to launch for a reserved due time that is DUE ({@code planned.nextFireAt() <= now}).
     *
     * @param grace  the normal lateness of a tick (two scheduler intervals): an occurrence less
     *               late than that is "on time", not missed
     * @param window the backfill window: nothing older than {@code now - window} is launched
     * @param max    the ceiling of the {@value #ALL} policy
     */
    public static List<Instant> fires(PlannedJob planned, Instant now, Duration grace, Duration window, int max) {
        Instant due = planned.nextFireAt();
        // The occurrences between the due time and now: at most a few in normal operation.
        // We only walk the window (plus one), not a year of outage minute by minute.
        Instant oldest = now.minus(window);
        Instant from = due.isBefore(oldest) ? oldest : due;
        List<Instant> missed = occurrences(planned.cron(), planned.timezone(), from, now, Math.max(max, 1) * 4 + 1);
        if (missed.isEmpty()) {
            return List.of();
        }
        Instant latest = missed.getLast();
        boolean onTime = !latest.isBefore(now.minus(grace));
        return switch (policy(planned.catchUp())) {
            case NONE -> onTime ? List.of(latest) : List.of();
            case ALL -> missed.size() <= max ? missed : missed.subList(missed.size() - max, missed.size());
            default -> List.of(latest);
        };
    }

    /** The normalized policy; an unknown value (old or corrupted row) means {@value #LAST}. */
    static String policy(String catchUp) {
        if (catchUp == null) {
            return LAST;
        }
        String p = catchUp.toLowerCase(Locale.ROOT);
        return POLICIES.contains(p) ? p : LAST;
    }

    /** True if the policy requested by a caller is absent or known. */
    public static boolean isValidPolicy(String catchUp) {
        return catchUp == null || POLICIES.contains(catchUp.toLowerCase(Locale.ROOT));
    }

    /**
     * Refuses (400, {@code code}) an unknown backfill policy BEFORE any write: otherwise the
     * value went into the database with the job and the schedule row read it as {@value #LAST}.
     */
    public static reactor.core.publisher.Mono<Void> checkCatchUp(Schedule schedule, graal.systems.system.StandardErrorCodes code) {
        if (schedule instanceof CronSchedule cron && !isValidPolicy(cron.getCatchUp())) {
            return reactor.core.publisher.Mono.error(code.wrapAsException("catch_up must be one of none, last, all"));
        }
        return reactor.core.publisher.Mono.empty();
    }

    /**
     * The row to write for {@code job}: empty if the job is not scheduled by cron (its row must then
     * be DELETED, so that a PATCH removing the cron really stops the triggering).
     */
    public static Optional<PlannedJob> plan(String tenantId, Job job, Instant now) {
        return plan(tenantId, job.getId(), job.getSchedule(), PlannedJob.JOB, now);
    }

    /** The same thing for a workflow (2026-10-06: its cron was read by nobody). */
    public static Optional<PlannedJob> plan(String tenantId, Workflow workflow, Instant now) {
        return plan(tenantId, workflow.getId(), workflow.getSchedule(), PlannedJob.WORKFLOW, now);
    }

    private static Optional<PlannedJob> plan(String tenantId, String id, Schedule schedule, String kind, Instant now) {
        if (!(schedule instanceof CronSchedule cronSchedule) || cronSchedule.getCron() == null) {
            return Optional.empty();
        }
        String cron = cronSchedule.getCron().asString();
        String timezone = (cronSchedule.getTimezone() == null ? ZoneId.of("UTC") : cronSchedule.getTimezone()).getId();
        return nextFire(cron, timezone, now).map(next -> new PlannedJob(tenantId, id, cron, timezone,
                cronSchedule.getInfrastructureId(), cronSchedule.getDeviceId(), next, kind, policy(cronSchedule.getCatchUp())));
    }
}
