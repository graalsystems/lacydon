// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.scheduler.planning;

import graal.systems.core.InternalAuthentication;
import graal.systems.core.SystemAuthentications;
import graal.systems.core.Tenant;
import graal.systems.jdbc.cluster.LeaderElection;
import graal.systems.system.JobRun;
import graal.systems.system.LogicalDate;
import graal.systems.system.PlannedJob;
import graal.systems.system.WorkflowRun;
import graal.systems.system.adapter.JobScheduleRepositoryAdapter;
import graal.systems.system.adapter.TenantRegistryAdapter;
import graal.systems.system.port.JobManagerInputPort;
import graal.systems.system.port.WorkflowManagerInputPort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;

class JobPlannerTest {

    private static final Instant NOW = Instant.parse("2026-09-30T10:00:00Z");

    private JobScheduleRepositoryAdapter schedules;
    private TenantRegistryAdapter tenants;
    private JobManagerInputPort jobs;
    private WorkflowManagerInputPort workflows;
    private JobPlanner planner;

    @BeforeEach
    void before() {
        this.schedules = Mockito.mock(JobScheduleRepositoryAdapter.class);
        this.tenants = Mockito.mock(TenantRegistryAdapter.class);
        this.jobs = Mockito.mock(JobManagerInputPort.class);
        this.workflows = Mockito.mock(WorkflowManagerInputPort.class);
        this.planner = planner(LeaderElection.ALWAYS);
        Tenant tenant = new Tenant();
        tenant.setId("energie-demo");
        Mockito.when(this.tenants.findTenantById("energie-demo")).thenReturn(Mono.just(tenant));
    }

    private JobPlanner planner(LeaderElection leadership) {
        return new JobPlanner(this.schedules, this.tenants, this.jobs, this.workflows, leadership, () -> NOW, false,
                Duration.ofSeconds(15), 20, Duration.ofHours(24), 24, "http://localhost:8089");
    }

    private static PlannedJob planned(String jobId) {
        return new PlannedJob("energie-demo", jobId, "* * * * *", "UTC", "infra-1", null, NOW);
    }

    @SuppressWarnings("unchecked")
    @Test
    @DisplayName("une échéance réservée donne un run NORMAL, sous l'identité système, avec la cible du cron")
    void unRunParEcheance() {
        Mockito.when(this.schedules.claimDue(eq(NOW), eq(20), any())).thenReturn(Flux.just(planned("job-1")));
        Mockito.when(this.jobs.createRunForJob(any(), eq("job-1"), any())).thenAnswer(inv -> {
            JobRun run = inv.getArgument(2);
            return ReactiveSecurityContextHolder.getContext().map(SecurityContext::getAuthentication).map(a -> {
                assertThat(((InternalAuthentication) a).isAdmin()).as("identité système").isTrue();
                run.setId("run-1");
                return run;
            });
        });

        StepVerifier.create(this.planner.tick(NOW))
                .assertNext(fired -> {
                    assertThat(fired.runId()).isEqualTo("run-1");
                    assertThat(fired.logicalDate()).isEqualTo(NOW);
                })
                .verifyComplete();
        ArgumentCaptor<JobRun> created = ArgumentCaptor.forClass(JobRun.class);
        Mockito.verify(this.jobs).createRunForJob(any(), eq("job-1"), created.capture());
        JobRun run = created.getValue();
        assertThat(run.getInfrastructureId()).isEqualTo("infra-1");
        assertThat(run.getName()).isEqualTo("cron-20260930-1000");
        assertThat(run.getOwner()).as("propriétaire = l'appelant système").isEqualTo(SystemAuthentications.SUBJECT);
        assertThat(LogicalDate.of(run)).contains(NOW.toString());

        ArgumentCaptor<Function<PlannedJob, Optional<Instant>>> next = ArgumentCaptor.forClass(Function.class);
        Mockito.verify(this.schedules).claimDue(eq(NOW), eq(20), next.capture());
        // L'échéance suivante est calculée depuis MAINTENANT : pas de rattrapage.
        assertThat(next.getValue().apply(planned("job-1"))).contains(NOW.plusSeconds(60));
    }

    @Test
    @DisplayName("une échéance en échec est journalisée et n'arrête pas les suivantes")
    void unEchecNArretePasLesAutres() {
        Mockito.when(this.schedules.claimDue(eq(NOW), anyInt(), any())).thenReturn(Flux.just(planned("job-ko"), planned("job-ok")));
        Mockito.when(this.jobs.createRunForJob(any(), eq("job-ko"), any())).thenReturn(Mono.error(new IllegalStateException("infrastructure supprimée")));
        Mockito.when(this.jobs.createRunForJob(any(), eq("job-ok"), any())).thenAnswer(inv -> {
            JobRun run = inv.getArgument(2);
            run.setId("run-ok");
            return Mono.just(run);
        });

        StepVerifier.create(this.planner.tick(NOW))
                .assertNext(fired -> assertThat(fired.runId()).isEqualTo("run-ok"))
                .verifyComplete();
    }

    private void runsCreated() {
        Mockito.when(this.jobs.createRunForJob(any(), any(), any())).thenAnswer(inv -> {
            JobRun run = inv.getArgument(2);
            run.setId("run-" + LogicalDate.of(run).orElse("?"));
            return Mono.just(run);
        });
    }

    @Test
    @DisplayName("RATTRAPAGE après une coupure de 3 h d'un cron horaire : last (défaut) = la dernière occurrence seule ; all = les trois ; none = rien")
    void rattrapageApresCoupure() {
        runsCreated();
        Instant due = NOW.minusSeconds(3 * 3600 - 60); // 07:01 : graal-api arrêté depuis
        for (String policy : new String[]{"last", "all", "none"}) {
            Mockito.clearInvocations(this.jobs);
            PlannedJob late = new PlannedJob("energie-demo", "job-h", "1 * * * *", "UTC", "infra-1", null, due, PlannedJob.JOB, policy);
            Mockito.when(this.schedules.claimDue(eq(NOW), anyInt(), any())).thenReturn(Flux.just(late));
            java.util.List<Instant> dates = this.planner.tick(NOW).map(JobPlanner.Fired::logicalDate).collectList().block();
            switch (policy) {
                case "last" -> assertThat(dates).containsExactly(Instant.parse("2026-09-30T09:01:00Z"));
                case "all" -> assertThat(dates).containsExactly(Instant.parse("2026-09-30T07:01:00Z"),
                        Instant.parse("2026-09-30T08:01:00Z"), Instant.parse("2026-09-30T09:01:00Z"));
                default -> assertThat(dates).isEmpty();
            }
        }
    }

    @Test
    @DisplayName("une occurrence À L'HEURE part aussi avec none ; une occurrence plus vieille que la fenêtre (24 h) ne part jamais")
    void alHeureEtFenetre() {
        runsCreated();
        PlannedJob onTime = new PlannedJob("energie-demo", "job-m", "* * * * *", "UTC", "infra-1", null, NOW, PlannedJob.JOB, "none");
        PlannedJob ancient = new PlannedJob("energie-demo", "job-d", "0 3 1 1 *", "UTC", "infra-1", null,
                Instant.parse("2025-01-01T03:00:00Z"), PlannedJob.JOB, "all");
        Mockito.when(this.schedules.claimDue(eq(NOW), anyInt(), any())).thenReturn(Flux.just(onTime, ancient));
        assertThat(this.planner.tick(NOW).map(JobPlanner.Fired::targetId).collectList().block()).containsExactly("job-m");
    }

    @Test
    @DisplayName("un WORKFLOW planifié par cron donne un run de workflow, avec sa date logique")
    void workflowPlanifie() {
        PlannedJob wf = new PlannedJob("energie-demo", "wf-1", "* * * * *", "UTC", "infra-1", null, NOW, PlannedJob.WORKFLOW, "last");
        Mockito.when(this.schedules.claimDue(eq(NOW), anyInt(), any())).thenReturn(Flux.just(wf));
        Mockito.when(this.workflows.createRunForWorkflow(any(), eq("wf-1"), any())).thenAnswer(inv -> {
            WorkflowRun run = inv.getArgument(2);
            run.setId("wr-1");
            return Mono.just(run);
        });
        StepVerifier.create(this.planner.tick(NOW))
                .assertNext(fired -> {
                    assertThat(fired.kind()).isEqualTo(PlannedJob.WORKFLOW);
                    assertThat(fired.runId()).isEqualTo("wr-1");
                })
                .verifyComplete();
        ArgumentCaptor<WorkflowRun> created = ArgumentCaptor.forClass(WorkflowRun.class);
        Mockito.verify(this.workflows).createRunForWorkflow(any(), eq("wf-1"), created.capture());
        assertThat(LogicalDate.of(created.getValue())).contains(NOW.toString());
        Mockito.verify(this.jobs, Mockito.never()).createRunForJob(any(), any(), any());
    }

    @Test
    @DisplayName("une réplique qui n'est pas leader ne réserve aucune échéance")
    void pasLeader() {
        JobPlanner follower = planner(new LeaderElection() {
            @Override
            public boolean isLeader() {
                return false;
            }

            @Override
            public Flux<Boolean> leadership() {
                return Flux.just(false);
            }
        });
        StepVerifier.create(follower.tick(NOW)).verifyComplete();
        Mockito.verify(this.schedules, Mockito.never()).claimDue(any(), anyInt(), any());
    }

    @Test
    @DisplayName("lot L2 : max_active_runs atteint, l'échéance du workflow est SAUTÉE (pas d'erreur, pas de run) et les suivantes partent")
    void concurrenceSautee() {
        PlannedJob plein = new PlannedJob("energie-demo", "wf-plein", "* * * * *", "UTC", "infra-1", null, NOW, PlannedJob.WORKFLOW, "last");
        PlannedJob libre = new PlannedJob("energie-demo", "wf-libre", "* * * * *", "UTC", "infra-1", null, NOW, PlannedJob.WORKFLOW, "last");
        Mockito.when(this.schedules.claimDue(eq(NOW), anyInt(), any())).thenReturn(Flux.just(plein, libre));
        Mockito.when(this.workflows.createRunForWorkflow(any(), eq("wf-plein"), any()))
                .thenReturn(Mono.error(graal.systems.system.StandardErrorCodes.WORKFLOW_CONCURRENCY.conflict("wf-plein", 1L, 1)));
        Mockito.when(this.workflows.createRunForWorkflow(any(), eq("wf-libre"), any())).thenAnswer(inv -> {
            WorkflowRun run = inv.getArgument(2);
            run.setId("wr-libre");
            return Mono.just(run);
        });
        StepVerifier.create(this.planner.tick(NOW))
                .assertNext(fired -> assertThat(fired.runId()).isEqualTo("wr-libre"))
                .verifyComplete();
    }
}
