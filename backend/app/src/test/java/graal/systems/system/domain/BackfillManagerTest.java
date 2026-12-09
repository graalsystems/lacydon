// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.domain;

import graal.systems.core.Tenant;
import graal.systems.security.rbac.RbacService;
import graal.systems.system.Backfill;
import graal.systems.system.CronSchedule;
import graal.systems.system.Crons;
import graal.systems.system.Job;
import graal.systems.system.PlannedJob;
import graal.systems.system.RunOnceSchedule;
import graal.systems.system.adapter.BackfillRepositoryAdapter;
import graal.systems.system.adapter.JobRepositoryAdapter;
import graal.systems.system.adapter.WorkflowRepositoryAdapter;
import graal.systems.system.port.JobManagerInputPort;
import graal.systems.system.port.WorkflowManagerInputPort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.time.Instant;
import java.time.ZoneId;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;

/**
 * Les backfills côté domaine (registre F3.12) : le DROIT d'abord (lancer un run de la cible), puis les
 * bornes (cible planifiée par cron, intervalle passé, au plus 100 dates, parallélisme 1 à 5), puis les
 * dates logiques calculées depuis le cron de la cible et sa cible d'exécution par défaut.
 */
class BackfillManagerTest {

    private static final Instant NOW = Instant.parse("2026-10-10T12:00:00Z");

    private BackfillRepositoryAdapter backfills;
    private JobRepositoryAdapter jobs;
    private RbacService rbac;
    private BackfillManager manager;
    private final Tenant tenant = new Tenant();
    private boolean allowed = true;

    @BeforeEach
    void before() {
        this.tenant.setId("t-a");
        this.backfills = Mockito.mock(BackfillRepositoryAdapter.class);
        this.jobs = Mockito.mock(JobRepositoryAdapter.class);
        this.rbac = Mockito.mock(RbacService.class);
        Mockito.when(this.rbac.doIfAnyPermissions(any(), anyList(), any(Mono.class))).thenAnswer(inv -> this.allowed
                ? inv.getArgument(2) : Mono.error(new IllegalStateException("UNAUTHORIZED")));
        Mockito.when(this.backfills.create(any(), any(), anyList())).thenAnswer(inv -> Mono.just(inv.getArgument(1)));
        this.manager = new BackfillManager(this.backfills, this.jobs, Mockito.mock(WorkflowRepositoryAdapter.class),
                Mockito.mock(JobManagerInputPort.class), Mockito.mock(WorkflowManagerInputPort.class), this.rbac,
                () -> NOW, 100, 5, "http://localhost:8089");
    }

    private void job(String cron) {
        Job job = new Job();
        job.setId("job-1");
        job.setProjectId("p-1");
        if (cron == null) {
            job.setSchedule(new RunOnceSchedule());
        } else {
            CronSchedule schedule = new CronSchedule();
            schedule.setCron(Crons.parse(cron));
            schedule.setTimezone(ZoneId.of("UTC"));
            schedule.setInfrastructureId("infra-cron");
            job.setSchedule(schedule);
        }
        Mockito.when(this.jobs.findJobByJobId(any(), Mockito.eq("job-1"))).thenReturn(Mono.just(job));
    }

    private static Backfill request(String start, String end, Integer parallel) {
        Backfill b = new Backfill();
        b.setStart(Instant.parse(start));
        b.setEnd(Instant.parse(end));
        b.setMaxParallel(parallel);
        return b;
    }

    @SuppressWarnings("unchecked")
    @Test
    @DisplayName("un cron quotidien sur 3 jours → 3 dates logiques (bornes comprises), sur l'infrastructure du cron, au parallélisme demandé")
    void datesDuCron() {
        job("0 2 * * *");
        StepVerifier.create(this.manager.createBackfill(this.tenant, PlannedJob.JOB, "job-1",
                        request("2026-10-01T00:00:00Z", "2026-10-03T02:00:00Z", 2)))
                .assertNext(b -> {
                    assertThat(b.getInfrastructureId()).isEqualTo("infra-cron");
                    assertThat(b.getMaxParallel()).isEqualTo(2);
                    assertThat(b.getKind()).isEqualTo(PlannedJob.JOB);
                })
                .verifyComplete();
        ArgumentCaptor<List<Instant>> dates = ArgumentCaptor.forClass(List.class);
        Mockito.verify(this.backfills).create(any(), any(), dates.capture());
        assertThat(dates.getValue()).containsExactly(Instant.parse("2026-10-01T02:00:00Z"),
                Instant.parse("2026-10-02T02:00:00Z"), Instant.parse("2026-10-03T02:00:00Z"));
    }

    @Test
    @DisplayName("le DROIT passe avant la validation : sans droit, un corps invalide est refusé pour le droit, et rien n'est écrit")
    void droitDAbord() {
        job("0 2 * * *");
        this.allowed = false;
        StepVerifier.create(this.manager.createBackfill(this.tenant, PlannedJob.JOB, "job-1",
                        request("2026-10-03T00:00:00Z", "2026-10-01T00:00:00Z", 99)))
                .expectErrorMessage("UNAUTHORIZED")
                .verify();
        Mockito.verify(this.backfills, Mockito.never()).create(any(), any(), anyList());
    }

    @Test
    @DisplayName("bornes : cible sans cron, fin dans le futur, début après la fin, parallélisme hors 1..5, plus de 100 dates → 400 BACKFILL_INVALID")
    void bornes() {
        job(null);
        expectInvalid(request("2026-10-01T00:00:00Z", "2026-10-02T00:00:00Z", 1), "not scheduled by cron");
        job("* * * * *");
        expectInvalid(request("2026-10-01T00:00:00Z", "2026-10-11T00:00:00Z", 1), "future");
        expectInvalid(request("2026-10-02T00:00:00Z", "2026-10-01T00:00:00Z", 1), "before");
        expectInvalid(request("2026-10-01T00:00:00Z", "2026-10-01T00:30:00Z", 6), "max_parallel");
        expectInvalid(request("2026-10-01T00:00:00Z", "2026-10-01T03:00:00Z", 1), "more than 100");
    }

    private void expectInvalid(Backfill request, String message) {
        StepVerifier.create(this.manager.createBackfill(this.tenant, PlannedJob.JOB, "job-1", request))
                .expectErrorSatisfies(e -> assertThat(e).hasMessageContaining("BACKFILL_INVALID").hasMessageContaining(message))
                .verify();
    }

    @Test
    @DisplayName("une cible absente (ou d'un autre locataire) → 404 JOB_NOT_FOUND, avant tout droit")
    void cibleAbsente() {
        Mockito.when(this.jobs.findJobByJobId(any(), any())).thenReturn(Mono.empty());
        StepVerifier.create(this.manager.createBackfill(this.tenant, PlannedJob.JOB, "inconnu",
                        request("2026-10-01T00:00:00Z", "2026-10-02T00:00:00Z", 1)))
                .expectErrorSatisfies(e -> assertThat(e).hasMessageContaining("JOB_NOT_FOUND"))
                .verify();
    }
}
