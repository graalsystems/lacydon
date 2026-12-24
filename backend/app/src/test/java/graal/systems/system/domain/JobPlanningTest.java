// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.domain;

import graal.systems.system.CronSchedule;
import graal.systems.system.Crons;
import graal.systems.system.Job;
import graal.systems.system.PlannedJob;
import graal.systems.system.RunOnceSchedule;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.ZoneId;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

class JobPlanningTest {

    private static Job job(String cron, String zone) {
        Job job = new Job();
        job.setId("job-1");
        CronSchedule schedule = new CronSchedule();
        schedule.setCron(Crons.parse(cron));
        schedule.setTimezone(ZoneId.of(zone));
        schedule.setInfrastructureId("infra-1");
        job.setSchedule(schedule);
        return job;
    }

    @Test
    @DisplayName("the next occurrence is STRICTLY after the given instant")
    void strictlyAfter() {
        Instant pile = Instant.parse("2026-09-30T10:05:00Z");
        assertThat(JobPlanning.nextFire("*/5 * * * *", "UTC", pile)).contains(Instant.parse("2026-09-30T10:10:00Z"));
        assertThat(JobPlanning.nextFire("*/5 * * * *", "UTC", pile.minusSeconds(1))).contains(pile);
    }

    @Test
    @DisplayName("the job's time zone is respected: 03:00 in Paris is 01:00 UTC in summer")
    void timeZone() {
        Instant after = Instant.parse("2026-07-01T00:00:00Z");
        assertThat(JobPlanning.nextFire("0 3 * * *", "Europe/Paris", after)).contains(Instant.parse("2026-07-01T01:00:00Z"));
    }

    @Test
    @DisplayName("no backfill: after a night of downtime, ONE occurrence, then the next one from now")
    void noCatchUp() {
        Instant wakeUp = Instant.parse("2026-09-30T08:00:30Z");
        // An "every minute" job stopped since 22:00: the next one is 08:01, not 22:01.
        assertThat(JobPlanning.nextFire("* * * * *", "UTC", wakeUp)).contains(Instant.parse("2026-09-30T08:01:00Z"));
    }

    @Test
    @DisplayName("a cron-scheduled job yields a row carrying its next occurrence and its target")
    void planCron() {
        Optional<PlannedJob> plan = JobPlanning.plan("energie-demo", job("0 * * * *", "UTC"), Instant.parse("2026-09-30T10:15:00Z"));
        assertThat(plan).hasValueSatisfying(p -> {
            assertThat(p.tenantId()).isEqualTo("energie-demo");
            assertThat(p.jobId()).isEqualTo("job-1");
            assertThat(p.cron()).isEqualTo("0 * * * *");
            assertThat(p.infrastructureId()).isEqualTo("infra-1");
            assertThat(p.nextFireAt()).isEqualTo(Instant.parse("2026-09-30T11:00:00Z"));
        });
    }

    @Test
    @DisplayName("a job that is not cron-scheduled has no row (a PATCH that removes the cron erases it)")
    void planRunOnce() {
        Job job = new Job();
        job.setId("job-2");
        job.setSchedule(new RunOnceSchedule());
        assertThat(JobPlanning.plan("energie-demo", job, Instant.now())).isEmpty();
    }
}
