// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.domain;

import graal.systems.core.InternalException;
import graal.systems.core.SystemAuthentications;
import graal.systems.core.Tenant;
import graal.systems.core.date.DefaultInstantFactory;
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.RbacService;
import graal.systems.security.rbac.Scope;
import graal.systems.system.Infrastructure;
import graal.systems.system.Job;
import graal.systems.system.Project;
import graal.systems.system.Workflow;
import graal.systems.system.WorkflowRun;
import graal.systems.system.adapter.InfrastructureRepositoryAdapter;
import graal.systems.system.adapter.JobRepositoryAdapter;
import graal.systems.system.adapter.ProjectRepositoryAdapter;
import graal.systems.system.adapter.WorkflowRepositoryAdapter;
import graal.systems.system.adapter.WorkflowSchedulerAdapter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static graal.systems.system.domain.WorkflowDagTest.job;
import static graal.systems.system.domain.WorkflowDagTest.script;
import static graal.systems.system.domain.WorkflowDagTest.sub;
import static graal.systems.system.domain.WorkflowDagTest.workflow;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;

/**
 * Le contrôle des étapes qui LANCENT quelque chose (2026-10-19), sous l'autorisation de l'appelant, à
 * l'écriture ET au lancement ({@code WorkflowManager#checkTasks}) : la faille corrigée le 2026-10-01
 * pour les jobs ne doit pas revenir par un script ou un sous-workflow, que le moteur lance en système.
 */
class WorkflowTaskRightsTest {

    private final Tenant tenant = new Tenant();
    private final Map<String, Workflow> workflows = new HashMap<>();
    /** Les droits de l'appelant : "type/id/permission". */
    private final Set<String> rights = new HashSet<>();
    private WorkflowRepositoryAdapter workflowStore;
    private WorkflowSchedulerAdapter scheduler;
    private WorkflowManager manager;

    @SuppressWarnings("unchecked")
    @BeforeEach
    void before() {
        this.tenant.setId("energie-demo");
        this.workflowStore = Mockito.mock(WorkflowRepositoryAdapter.class);
        this.scheduler = Mockito.mock(WorkflowSchedulerAdapter.class);
        RbacService rbac = Mockito.mock(RbacService.class);
        JobRepositoryAdapter jobs = Mockito.mock(JobRepositoryAdapter.class);
        InfrastructureRepositoryAdapter infrastructures = Mockito.mock(InfrastructureRepositoryAdapter.class);
        ProjectRepositoryAdapter projects = Mockito.mock(ProjectRepositoryAdapter.class);
        Mockito.when(this.workflowStore.findWorkflowById(any(), anyString()))
                .thenAnswer(i -> Mono.justOrEmpty(this.workflows.get((String) i.getArgument(1))));
        Mockito.when(jobs.findJobByJobId(any(), anyString())).thenAnswer(i -> {
            Job job = new Job();
            job.setId(i.getArgument(1));
            job.setProjectId("projet-1");
            return Mono.just(job);
        });
        Mockito.when(rbac.hasAnyPermissions(any(Tenant.class), anyList())).thenAnswer(i -> Mono.just(
                ((List<Scope>) i.getArgument(1)).stream().anyMatch(s -> this.rights.contains(s.getType() + "/" + s.getId() + "/" + s.getPermission()))));
        // Le lancement d'un workflow (droit sur le workflow lui-même) passe : on teste les étapes.
        Mockito.when(rbac.doIfAnyPermissions(any(Tenant.class), anyList(), any(Mono.class))).thenAnswer(i -> i.getArgument(2));
        Mockito.when(rbac.doIfPermission(any(Tenant.class), any(Scope.class), any(Mono.class))).thenAnswer(i -> i.getArgument(2));
        Mockito.when(rbac.doIfPermission(any(Tenant.class), anyString(), anyString(), anyString(), any(Mono.class))).thenAnswer(i -> i.getArgument(4));
        Mockito.when(infrastructures.findInfrastructureById(any(), eq("infra-1"))).thenReturn(Mono.just(new Infrastructure()));
        Project project = new Project();
        project.setId("projet-1");
        Mockito.when(projects.findProjectById(any(), eq("projet-1"))).thenReturn(Mono.just(project));
        Mockito.when(this.workflowStore.createRunForWorkflow(any(), any(), any())).thenAnswer(i -> Mono.just(i.getArgument(2)));
        Mockito.when(this.scheduler.run(any(), any(), any())).thenAnswer(i -> Mono.just(i.getArgument(2)));
        this.manager = new WorkflowManager(this.workflowStore, this.scheduler, new DefaultInstantFactory(), null, null, rbac,
                null, infrastructures, null, null, projects, jobs);
    }

    private Workflow declare(String id, Workflow wf) {
        wf.setId(id);
        wf.setProjectId("projet-1");
        this.workflows.put(id, wf);
        return wf;
    }

    private void allow(String type, String id, String permission) {
        this.rights.add(type + "/" + id + "/" + permission);
    }

    private Mono<Void> check(Workflow wf) {
        return this.manager.checkTasks(this.tenant, "projet-1", wf.getId(), wf.getTasks());
    }

    @Test
    @DisplayName("sous-workflow : l'appelant doit pouvoir lancer la cible (projet ou workflow), sinon 400 WORKFLOW_INVALID")
    void sousWorkflowExigeLeDroitDeLancer() {
        declare("wf-enfant", workflow(job("e1")));
        Workflow parent = declare("wf-1", workflow(sub("enfant", "wf-enfant")));
        StepVerifier.create(check(parent)).expectErrorSatisfies(e -> org.assertj.core.api.Assertions.assertThat(e)
                .isInstanceOf(InternalException.class).hasMessageContaining("wf-enfant")).verify();

        allow(CommonActions.WORKFLOW, "wf-enfant", CommonActions.RUN_CREATE);
        StepVerifier.create(check(parent)).as("droit sur l'enfant, mais pas sur SON job").expectError(InternalException.class).verify();

        allow(CommonActions.JOB, "job-e1", CommonActions.RUN_CREATE);
        StepVerifier.create(check(parent)).verifyComplete();
    }

    @Test
    @DisplayName("sous-workflow d'un autre projet, ou inconnu : refusé (même réponse)")
    void sousWorkflowHorsProjet() {
        allow(CommonActions.PROJECT, "projet-1", CommonActions.RUN_CREATE);
        Workflow ailleurs = declare("wf-ailleurs", workflow(job("e1")));
        ailleurs.setProjectId("projet-q");
        StepVerifier.create(check(declare("wf-1", workflow(sub("x", "wf-ailleurs"))))).expectError(InternalException.class).verify();
        StepVerifier.create(check(declare("wf-2", workflow(sub("x", "wf-fantome"))))).expectError(InternalException.class).verify();
    }

    @Test
    @DisplayName("cycles refusés : a → b → a, et un workflow qui se viserait par un détour")
    void cycles() {
        allow(CommonActions.PROJECT, "projet-1", CommonActions.RUN_CREATE);
        declare("wf-b", workflow(sub("vers-a", "wf-a")));
        Workflow a = declare("wf-a", workflow(sub("vers-b", "wf-b")));
        StepVerifier.create(check(a)).expectErrorSatisfies(e -> org.assertj.core.api.Assertions.assertThat(e)
                .hasMessageContaining("cycle")).verify();
        // b → c → b : un cycle sous la racine aussi.
        declare("wf-c", workflow(sub("vers-b", "wf-b2")));
        declare("wf-b2", workflow(sub("vers-c", "wf-c")));
        StepVerifier.create(check(declare("wf-r", workflow(sub("x", "wf-b2"))))).expectError(InternalException.class).verify();
        // Un losange (r → x, r → y, x → z, y → z) n'est pas un cycle.
        declare("wf-z", workflow(job("z")));
        declare("wf-x", workflow(sub("z", "wf-z")));
        declare("wf-y", workflow(sub("z", "wf-z")));
        StepVerifier.create(check(declare("wf-l", workflow(sub("x", "wf-x"), sub("y", "wf-y"))))).verifyComplete();
    }

    @Test
    @DisplayName("au plus MAX_NESTING niveaux de sous-workflows")
    void profondeur() {
        allow(CommonActions.PROJECT, "projet-1", CommonActions.RUN_CREATE);
        declare("wf-n0", workflow(job("feuille")));
        for (int i = 1; i <= WorkflowDag.MAX_NESTING + 1; i++) {
            declare("wf-n" + i, workflow(sub("s", "wf-n" + (i - 1))));
        }
        StepVerifier.create(check(this.workflows.get("wf-n" + WorkflowDag.MAX_NESTING))).verifyComplete();
        StepVerifier.create(check(this.workflows.get("wf-n" + (WorkflowDag.MAX_NESTING + 1))))
                .expectErrorSatisfies(e -> org.assertj.core.api.Assertions.assertThat(e).hasMessageContaining("nested")).verify();
    }

    @Test
    @DisplayName("script : /run/create sur le PROJET exigé (un droit sur le seul workflow ne suffit pas)")
    void scriptExigeLeProjet() {
        Workflow wf = declare("wf-1", workflow(script("s", "echo")));
        allow(CommonActions.WORKFLOW, "wf-1", CommonActions.RUN_CREATE);
        StepVerifier.create(check(wf)).expectErrorSatisfies(e -> org.assertj.core.api.Assertions.assertThat(e)
                .hasMessageContaining("/run/create on the project")).verify();
        allow(CommonActions.PROJECT, "projet-1", CommonActions.RUN_CREATE);
        StepVerifier.create(check(wf)).verifyComplete();
    }

    @Test
    @DisplayName("AU LANCEMENT : droits retirés sur le sous-workflow depuis l'écriture → refusé, et rien n'est confié au moteur")
    void droitsRefusesAuLancement() {
        declare("wf-enfant", workflow(job("e1")));
        declare("wf-1", workflow(sub("enfant", "wf-enfant")));
        WorkflowRun run = new WorkflowRun();
        run.setInfrastructureId("infra-1");
        StepVerifier.create(this.manager.createRunForWorkflow(this.tenant, "wf-1", run)
                        .contextWrite(ReactiveSecurityContextHolder.withAuthentication(SystemAuthentications.system("energie-demo", null))))
                .expectErrorSatisfies(e -> org.assertj.core.api.Assertions.assertThat(e).isInstanceOf(InternalException.class)
                        .hasMessageContaining("wf-enfant"))
                .verify();
        Mockito.verify(this.scheduler, Mockito.never()).run(any(), any(), any());

        allow(CommonActions.PROJECT, "projet-1", CommonActions.RUN_CREATE);
        WorkflowRun second = new WorkflowRun();
        second.setInfrastructureId("infra-1");
        StepVerifier.create(this.manager.createRunForWorkflow(this.tenant, "wf-1", second)
                        .contextWrite(ReactiveSecurityContextHolder.withAuthentication(SystemAuthentications.system("energie-demo", null))))
                .expectNextCount(1)
                .verifyComplete();
        Mockito.verify(this.scheduler).run(any(), any(), any());
    }
}
