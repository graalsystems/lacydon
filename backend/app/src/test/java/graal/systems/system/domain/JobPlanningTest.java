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
    @DisplayName("l'échéance suivante est STRICTEMENT après l'instant donné")
    void strictementApres() {
        Instant pile = Instant.parse("2026-09-30T10:05:00Z");
        assertThat(JobPlanning.nextFire("*/5 * * * *", "UTC", pile)).contains(Instant.parse("2026-09-30T10:10:00Z"));
        assertThat(JobPlanning.nextFire("*/5 * * * *", "UTC", pile.minusSeconds(1))).contains(pile);
    }

    @Test
    @DisplayName("le fuseau du job est respecté : 03:00 à Paris, c'est 01:00 UTC en été")
    void fuseau() {
        Instant apres = Instant.parse("2026-07-01T00:00:00Z");
        assertThat(JobPlanning.nextFire("0 3 * * *", "Europe/Paris", apres)).contains(Instant.parse("2026-07-01T01:00:00Z"));
    }

    @Test
    @DisplayName("aucun rattrapage : après une nuit d'arrêt, UNE échéance, puis la suivante depuis maintenant")
    void aucunRattrapage() {
        Instant reveil = Instant.parse("2026-09-30T08:00:30Z");
        // Un job « toutes les minutes » arrêté depuis 22:00 : la prochaine est 08:01, pas 22:01.
        assertThat(JobPlanning.nextFire("* * * * *", "UTC", reveil)).contains(Instant.parse("2026-09-30T08:01:00Z"));
    }

    @Test
    @DisplayName("un job planifié par cron donne une ligne portant sa prochaine échéance et sa cible")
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
    @DisplayName("un job qui n'est pas planifié par cron n'a pas de ligne (un PATCH qui retire le cron l'efface)")
    void planRunOnce() {
        Job job = new Job();
        job.setId("job-2");
        job.setSchedule(new RunOnceSchedule());
        assertThat(JobPlanning.plan("energie-demo", job, Instant.now())).isEmpty();
    }
}
