// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.domain;

import graal.systems.core.ConflictException;
import graal.systems.core.InternalException;
import graal.systems.core.Metadata;
import graal.systems.core.SystemAuthentications;
import graal.systems.core.Tenant;
import graal.systems.core.date.DefaultInstantFactory;
import graal.systems.security.rbac.RbacService;
import graal.systems.security.rbac.Scope;
import graal.systems.system.Infrastructure;
import graal.systems.system.Project;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.Workflow;
import graal.systems.system.WorkflowRun;
import graal.systems.system.WorkflowRunStep;
import graal.systems.system.adapter.InfrastructureRepositoryAdapter;
import graal.systems.system.adapter.ProjectRepositoryAdapter;
import graal.systems.system.adapter.WorkflowRepositoryAdapter;
import graal.systems.system.adapter.WorkflowRunStepRepositoryAdapter;
import graal.systems.system.adapter.WorkflowSchedulerAdapter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import reactor.core.scheduler.Schedulers;

import static graal.systems.system.domain.WorkflowDagTest.job;
import static graal.systems.system.domain.WorkflowDagTest.workflow;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;

/**
 * Lot L2 (2026-10-21) côté gestionnaire : le plafond {@code max_active_runs} (409), les paramètres du run (400),
 * la validation à l'écriture (400) et le rejeu d'un run terminé (droit AVANT validation, 409 si pas terminé,
 * étapes réussies reprises).
 */
class WorkflowSemanticsManagerTest {

    private WorkflowRepositoryAdapter workflows;
    private WorkflowSchedulerAdapter scheduler;
    private RbacService rbac;
    private WorkflowRunStepRepositoryAdapter steps;
    private WorkflowManager manager;
    private Workflow wf;

    @SuppressWarnings("unchecked")
    @BeforeEach
    void before() {
        this.workflows = Mockito.mock(WorkflowRepositoryAdapter.class);
        this.scheduler = Mockito.mock(WorkflowSchedulerAdapter.class);
        this.rbac = Mockito.mock(RbacService.class);
        this.steps = Mockito.mock(WorkflowRunStepRepositoryAdapter.class);
        InfrastructureRepositoryAdapter infrastructures = Mockito.mock(InfrastructureRepositoryAdapter.class);
        ProjectRepositoryAdapter projects = Mockito.mock(ProjectRepositoryAdapter.class);
        Mockito.when(this.rbac.doIfPermission(any(Tenant.class), any(Scope.class), any(Mono.class))).thenAnswer(i -> i.getArgument(2));
        Mockito.when(this.rbac.doIfAnyPermissions(any(Tenant.class), anyList(), any(Mono.class))).thenAnswer(i -> i.getArgument(2));
        Mockito.when(this.rbac.doIfPermission(any(Tenant.class), anyString(), anyString(), anyString(), any(Mono.class))).thenAnswer(i -> i.getArgument(4));
        Mockito.when(this.rbac.hasAnyPermissions(any(Tenant.class), anyList())).thenReturn(Mono.just(true));
        this.wf = workflow(job("a"), job("b", "a"));
        this.wf.setId("wf-1");
        this.wf.setProjectId("projet-1");
        Project project = new Project();
        project.setId("projet-1");
        Mockito.when(this.workflows.findWorkflowById(any(), eq("wf-1"))).thenReturn(Mono.just(this.wf));
        Mockito.when(infrastructures.findInfrastructureById(any(), eq("infra-1"))).thenReturn(Mono.just(new Infrastructure()));
        Mockito.when(projects.findProjectById(any(), eq("projet-1"))).thenReturn(Mono.just(project));
        Mockito.when(this.workflows.createRunForWorkflow(any(), any(), any())).thenAnswer(i -> {
            WorkflowRun created = i.getArgument(2);
            created.setId("wr-new");
            return Mono.just(created);
        });
        Mockito.when(this.scheduler.run(any(), any(), any())).thenAnswer(i -> Mono.just(i.getArgument(2)));
        Mockito.when(this.workflows.countActiveRuns(any(), anyString())).thenReturn(Mono.just(0L));
        Mockito.when(this.workflows.lockRunAdmission(any(), anyString())).thenReturn(Mono.empty());
        graal.systems.system.adapter.JobRepositoryAdapter jobs = Mockito.mock(graal.systems.system.adapter.JobRepositoryAdapter.class);
        Mockito.when(jobs.findJobByJobId(any(), anyString())).thenAnswer(i -> {
            graal.systems.system.Job job = new graal.systems.system.Job();
            job.setId(i.getArgument(1));
            job.setProjectId("projet-1");
            return Mono.just(job);
        });
        graal.systems.system.port.ProjectManagerInputPort projectManager = Mockito.mock(graal.systems.system.port.ProjectManagerInputPort.class);
        Mockito.when(projectManager.findProjectById(any(), anyString())).thenReturn(Mono.just(project));
        this.manager = new WorkflowManager(this.workflows, this.scheduler, new DefaultInstantFactory(), null, null, this.rbac,
                null, infrastructures, null, projectManager, projects, jobs);
        this.manager.setWorkflowRunStepRepositoryAdapter(this.steps);
    }

    private <T> Mono<T> asSystem(Mono<T> mono) {
        return mono.contextWrite(ReactiveSecurityContextHolder.withAuthentication(SystemAuthentications.system("energie-demo", null)));
    }

    private static WorkflowRun run() {
        WorkflowRun run = new WorkflowRun();
        run.setInfrastructureId("infra-1");
        return run;
    }

    private static void assertRefusal(Throwable e, String code) {
        assertThat(e).isInstanceOf(InternalException.class);
        assertThat(((InternalException) e).getError().getCode()).isEqualTo(code);
    }

    @Test
    @DisplayName("max_active_runs atteint : 409 workflow_concurrency, aucun run créé ; en dessous : le run part")
    void plafond() {
        this.wf.setMaxActiveRuns(2);
        Mockito.when(this.workflows.countActiveRuns(any(), eq("wf-1"))).thenReturn(Mono.just(2L));
        StepVerifier.create(asSystem(this.manager.createRunForWorkflow(new Tenant(), "wf-1", run())))
                .expectErrorSatisfies(e -> {
                    assertThat(e).isInstanceOf(ConflictException.class);
                    assertRefusal(e, "workflow_concurrency");
                })
                .verify();
        Mockito.verify(this.workflows, Mockito.never()).createRunForWorkflow(any(), any(), any());

        Mockito.when(this.workflows.countActiveRuns(any(), eq("wf-1"))).thenReturn(Mono.just(1L));
        StepVerifier.create(asSystem(this.manager.createRunForWorkflow(new Tenant(), "wf-1", run()))).expectNextCount(1).verifyComplete();
    }

    @Test
    @DisplayName("sans max_active_runs : illimité, le compte n'est même pas lu")
    void illimite() {
        StepVerifier.create(asSystem(this.manager.createRunForWorkflow(new Tenant(), "wf-1", run()))).expectNextCount(1).verifyComplete();
        Mockito.verify(this.workflows, Mockito.never()).countActiveRuns(any(), anyString());
    }

    @Test
    @DisplayName("paramètres de run invalides : 400 WORKFLOW_INVALID, aucun run créé")
    void parametresInvalides() {
        WorkflowRun run = run();
        run.setParameters(List.of("sans-egal"));
        StepVerifier.create(asSystem(this.manager.createRunForWorkflow(new Tenant(), "wf-1", run)))
                .expectErrorSatisfies(e -> assertRefusal(e, "WORKFLOW_INVALID"))
                .verify();
        Mockito.verify(this.workflows, Mockito.never()).createRunForWorkflow(any(), any(), any());
    }

    @Test
    @DisplayName("écriture : timeout_seconds hors bornes ou max_active_runs < 1 → 400 WORKFLOW_INVALID, rien n'est écrit")
    void ecritureBornee() {
        Workflow old = workflow(job("a"));
        old.setId("wf-1");
        old.setProjectId("projet-1");
        Workflow hors = workflow(job("a"));
        ((graal.systems.system.JobTask) hors.getTasks().getFirst()).setTimeoutSeconds(86401);
        StepVerifier.create(asSystem(this.manager.updateWorkflow(new Tenant(), old, hors)))
                .expectErrorSatisfies(e -> assertRefusal(e, "WORKFLOW_INVALID")).verify();
        Workflow plafond = workflow(job("a"));
        plafond.setMaxActiveRuns(0);
        StepVerifier.create(asSystem(this.manager.updateWorkflow(new Tenant(), old, plafond)))
                .expectErrorSatisfies(e -> assertRefusal(e, "WORKFLOW_INVALID")).verify();
        Mockito.verify(this.workflows, Mockito.never()).updateWorkflow(any(), any());
        Workflow createHors = workflow(job("a"));
        ((graal.systems.system.JobTask) createHors.getTasks().getFirst()).setTimeoutSeconds(0);
        StepVerifier.create(asSystem(this.manager.createWorkflow(new Tenant(), new Project(), createHors)))
                .expectErrorSatisfies(e -> assertRefusal(e, "WORKFLOW_INVALID")).verify();
    }

    private WorkflowRun origin(String status) {
        WorkflowRun origin = new WorkflowRun();
        origin.setId("wr-old");
        origin.setWorkflowId("wf-1");
        origin.setName("nightly");
        origin.setStatus(status);
        origin.setInfrastructureId("infra-1");
        origin.setParameters(List.of("env=prod"));
        Metadata metadata = new Metadata();
        metadata.set("graal.systems/logical-date", "2026-10-20T00:00:00Z");
        origin.setMetadata(metadata);
        Mockito.when(this.workflows.findRunByWorkflowIdAndRunId(any(), eq("wf-1"), eq("wr-old"))).thenReturn(Mono.just(origin));
        return origin;
    }

    private static WorkflowRunStep step(String name, int attempt, String status) {
        return new WorkflowRunStep("wr-old", "energie-demo", name, attempt, "job-" + name, "run-" + name, status, null, null, null);
    }

    @Test
    @DisplayName("rerun d'un run terminé : nouveau run, rerun_of, paramètres repris ; les étapes réussies sont reprises, les autres non")
    void rerun() {
        origin("failed");
        Mockito.when(this.steps.findSteps("wr-old")).thenReturn(Flux.just(
                step("a", 1, WorkflowRunStep.SUCCEEDED), step("b", 1, WorkflowRunStep.FAILED), step("b", 2, WorkflowRunStep.FAILED)));
        Mockito.when(this.steps.reserve(any())).thenReturn(Mono.just(true));
        Tenant tenant = new Tenant();
        tenant.setId("energie-demo");

        StepVerifier.create(asSystem(this.manager.rerunWorkflowRun(tenant, "wf-1", "wr-old")))
                .assertNext(r -> {
                    assertThat(r.getId()).isEqualTo("wr-new");
                    assertThat(r.getMetadata().any()).containsEntry("rerun_of", "wr-old").containsKey("graal.systems/logical-date");
                    assertThat(r.getParameters()).containsExactly("env=prod");
                    assertThat(r.getInfrastructureId()).isEqualTo("infra-1");
                    assertThat(r.getName()).isEqualTo("nightly (rerun)");
                    assertThat(r.getStatus()).isEqualTo("unknown");
                })
                .verifyComplete();
        ArgumentCaptor<WorkflowRunStep> reserved = ArgumentCaptor.forClass(WorkflowRunStep.class);
        Mockito.verify(this.steps).reserve(reserved.capture());
        assertThat(reserved.getValue().workflowRunId()).as("repris dans le NOUVEAU run").isEqualTo("wr-new");
        assertThat(reserved.getValue().taskName()).isEqualTo("a");
        assertThat(reserved.getValue().status()).isEqualTo(WorkflowRunStep.SUCCEEDED);
        assertThat(reserved.getValue().jobRunId()).isEqualTo("run-a");
        // Les étapes sont reprises AVANT que le run ne soit confié à l'ordonnanceur (qui le passe running).
        var order = Mockito.inOrder(this.steps, this.scheduler);
        order.verify(this.steps).reserve(any());
        order.verify(this.scheduler).run(any(), any(), any());
    }

    @Test
    @DisplayName("rerun d'un run PAS terminé : 409 workflow_run_not_finished, rien n'est créé")
    void rerunPasTermine() {
        origin("running");
        StepVerifier.create(asSystem(this.manager.rerunWorkflowRun(new Tenant(), "wf-1", "wr-old")))
                .expectErrorSatisfies(e -> {
                    assertThat(e).isInstanceOf(ConflictException.class);
                    assertRefusal(e, "workflow_run_not_finished");
                })
                .verify();
        Mockito.verify(this.workflows, Mockito.never()).createRunForWorkflow(any(), any(), any());
    }

    @Test
    @DisplayName("rerun : le droit de lancer est contrôlé AVANT le run d'origine (un refus ne révèle ni 404 ni 409)")
    @SuppressWarnings("unchecked")
    void rerunDroitAvantValidation() {
        origin("running");
        Mockito.when(this.rbac.doIfAnyPermissions(any(Tenant.class), anyList(), any(Mono.class)))
                .thenReturn(Mono.error(graal.systems.core.SharedErrorCodes.UNAUTHORIZED.wrapAsException("/run/create")));
        StepVerifier.create(asSystem(this.manager.rerunWorkflowRun(new Tenant(), "wf-1", "wr-old")))
                .expectErrorSatisfies(e -> assertRefusal(e, "UNAUTHORIZED"))
                .verify();
        Mockito.verify(this.workflows, Mockito.never()).createRunForWorkflow(any(), any(), any());
        ArgumentCaptor<List<Scope>> scopes = ArgumentCaptor.forClass(List.class);
        Mockito.verify(this.rbac).doIfAnyPermissions(any(Tenant.class), scopes.capture(), any(Mono.class));
        assertThat(scopes.getValue()).extracting(Scope::toString).anyMatch(x -> x.contains("projet-1")).anyMatch(x -> x.contains("wf-1"));
    }

    @Test
    @DisplayName("rerun d'un run inconnu : 404 (NothingWrittenException RUN_NOT_FOUND)")
    void rerunInconnu() {
        Mockito.when(this.workflows.findRunByWorkflowIdAndRunId(any(), eq("wf-1"), eq("absent"))).thenReturn(Mono.empty());
        StepVerifier.create(asSystem(this.manager.rerunWorkflowRun(new Tenant(), "wf-1", "absent")))
                .expectError(graal.systems.core.NothingWrittenException.class)
                .verify();
    }

    /**
     * Un faux adaptateur à transaction : {@code lockRunAdmission} prend un verrou (un par workflow) que seule la FIN
     * de l'appel (le COMMIT / ROLLBACK de la vraie transaction) relâche ; {@code countActiveRuns} est lent exprès
     * (la fenêtre de la course) ; l'insertion incrémente le compte.
     */
    private AtomicInteger transactionalFake(boolean lockWorks) {
        AtomicInteger active = new AtomicInteger();
        Semaphore lock = new Semaphore(1);
        Mockito.doReturn(Mono.deferContextual(ctx -> Mono.<Void>fromRunnable(() -> {
            if (lockWorks) {
                lock.acquireUninterruptibly();
                ((AtomicBoolean) ctx.get("held")).set(true);
            }
        }).subscribeOn(Schedulers.boundedElastic()))).when(this.workflows).lockRunAdmission(any(), anyString());
        Mockito.doAnswer(i -> Mono.fromCallable(() -> (long) active.get()).delayElement(Duration.ofMillis(30)))
                .when(this.workflows).countActiveRuns(any(), anyString());
        Mockito.doAnswer(i -> {
            WorkflowRun created = i.getArgument(2);
            created.setId("wr-" + active.incrementAndGet());
            return Mono.just(created);
        }).when(this.workflows).createRunForWorkflow(any(), any(), any());
        this.release = held -> {
            if (held.getAndSet(false)) {
                lock.release();
            }
        };
        return active;
    }

    private java.util.function.Consumer<AtomicBoolean> release;

    /** Un appel « dans sa transaction » : le verrou n'est relâché qu'à la fin, succès, refus ou annulation. */
    private <T> Mono<T> inTransaction(Mono<T> call) {
        return Mono.defer(() -> {
            AtomicBoolean held = new AtomicBoolean();
            return asSystem(call).contextWrite(c -> c.put("held", held)).doFinally(signal -> this.release.accept(held));
        });
    }

    private void launchConcurrently(int n, int max, boolean rerun, AtomicInteger active, boolean lockWorks) {
        this.wf.setMaxActiveRuns(max);
        if (rerun) {
            origin("failed");
            Mockito.when(this.steps.findSteps("wr-old")).thenReturn(Flux.empty());
        }
        Tenant tenant = new Tenant();
        tenant.setId("energie-demo");
        List<Object> outcomes = Flux.range(0, n)
                .flatMap(i -> inTransaction(rerun
                                ? this.manager.rerunWorkflowRun(tenant, "wf-1", "wr-old")
                                : this.manager.createRunForWorkflow(tenant, "wf-1", run()))
                        .<Object>map(r -> r)
                        .onErrorResume(e -> Mono.just(e)), n)
                .subscribeOn(Schedulers.parallel())
                .collectList().block(Duration.ofSeconds(30));
        long accepted = outcomes.stream().filter(o -> o instanceof WorkflowRun).count();
        long refused = outcomes.stream().filter(o -> o instanceof ConflictException
                && "workflow_concurrency".equals(((InternalException) o).getError().getCode())).count();
        if (lockWorks) {
            assertThat(accepted).as("au plus max_active_runs acceptés").isEqualTo(max);
            assertThat(refused).as("les autres en 409 workflow_concurrency").isEqualTo(n - max);
            assertThat(active.get()).isEqualTo(max);
        } else {
            // Témoin négatif : sans verrou, la course est réelle (sinon le test ne prouverait rien).
            assertThat(accepted).as("sans verrou, le plafond est dépassé").isGreaterThan(max);
        }
    }

    @Test
    @DisplayName("N lancements simultanés : au plus max_active_runs acceptés, les autres en 409 (verrou d'admission)")
    void lancementsConcurrents() {
        launchConcurrently(16, 3, false, transactionalFake(true), true);
    }

    @Test
    @DisplayName("N rejeux simultanés d'un run terminé : au plus max_active_runs acceptés, les autres en 409")
    void rejeuxConcurrents() {
        launchConcurrently(16, 3, true, transactionalFake(true), true);
    }

    @Test
    @DisplayName("témoin : sans verrou d'admission, le même scénario dépasse le plafond (la course existe)")
    void temoinSansVerrou() {
        launchConcurrently(16, 3, false, transactionalFake(false), false);
    }
}
