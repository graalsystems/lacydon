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
 * The check of steps that LAUNCH something (2026-10-19), under the caller's authorization, on
 * write AND at launch ({@code WorkflowManager#checkTasks}): the flaw fixed on 2026-10-01
 * for jobs must not come back through a script or a sub-workflow, which the engine launches as system.
 */
class WorkflowTaskRightsTest {

    private final Tenant tenant = new Tenant();
    private final Map<String, Workflow> workflows = new HashMap<>();
    /** The caller's permissions: "type/id/permission". */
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
            job.setProjectId("project-1");
            return Mono.just(job);
        });
        Mockito.when(rbac.hasAnyPermissions(any(Tenant.class), anyList())).thenAnswer(i -> Mono.just(
                ((List<Scope>) i.getArgument(1)).stream().anyMatch(s -> this.rights.contains(s.getType() + "/" + s.getId() + "/" + s.getPermission()))));
        // Launching a workflow (permission on the workflow itself) passes: we test the steps.
        Mockito.when(rbac.doIfAnyPermissions(any(Tenant.class), anyList(), any(Mono.class))).thenAnswer(i -> i.getArgument(2));
        Mockito.when(rbac.doIfPermission(any(Tenant.class), any(Scope.class), any(Mono.class))).thenAnswer(i -> i.getArgument(2));
        Mockito.when(rbac.doIfPermission(any(Tenant.class), anyString(), anyString(), anyString(), any(Mono.class))).thenAnswer(i -> i.getArgument(4));
        Mockito.when(infrastructures.findInfrastructureById(any(), eq("infra-1"))).thenReturn(Mono.just(new Infrastructure()));
        Project project = new Project();
        project.setId("project-1");
        Mockito.when(projects.findProjectById(any(), eq("project-1"))).thenReturn(Mono.just(project));
        Mockito.when(this.workflowStore.createRunForWorkflow(any(), any(), any())).thenAnswer(i -> Mono.just(i.getArgument(2)));
        Mockito.when(this.scheduler.run(any(), any(), any())).thenAnswer(i -> Mono.just(i.getArgument(2)));
        this.manager = new WorkflowManager(this.workflowStore, this.scheduler, new DefaultInstantFactory(), null, null, rbac,
                null, infrastructures, null, null, projects, jobs);
    }

    private Workflow declare(String id, Workflow wf) {
        wf.setId(id);
        wf.setProjectId("project-1");
        this.workflows.put(id, wf);
        return wf;
    }

    private void allow(String type, String id, String permission) {
        this.rights.add(type + "/" + id + "/" + permission);
    }

    private Mono<Void> check(Workflow wf) {
        return this.manager.checkTasks(this.tenant, "project-1", wf.getId(), wf.getTasks());
    }

    @Test
    @DisplayName("sub-workflow: the caller must be able to launch the target (project or workflow), otherwise 400 WORKFLOW_INVALID")
    void subWorkflowRequiresTheLaunchPermission() {
        declare("wf-child", workflow(job("e1")));
        Workflow parent = declare("wf-1", workflow(sub("child", "wf-child")));
        StepVerifier.create(check(parent)).expectErrorSatisfies(e -> org.assertj.core.api.Assertions.assertThat(e)
                .isInstanceOf(InternalException.class).hasMessageContaining("wf-child")).verify();

        allow(CommonActions.WORKFLOW, "wf-child", CommonActions.RUN_CREATE);
        StepVerifier.create(check(parent)).as("permission on the child, but not on ITS job").expectError(InternalException.class).verify();

        allow(CommonActions.JOB, "job-e1", CommonActions.RUN_CREATE);
        StepVerifier.create(check(parent)).verifyComplete();
    }

    @Test
    @DisplayName("sub-workflow from another project, or unknown: refused (same answer)")
    void subWorkflowOutsideProject() {
        allow(CommonActions.PROJECT, "project-1", CommonActions.RUN_CREATE);
        Workflow elsewhere = declare("wf-elsewhere", workflow(job("e1")));
        elsewhere.setProjectId("project-q");
        StepVerifier.create(check(declare("wf-1", workflow(sub("x", "wf-elsewhere"))))).expectError(InternalException.class).verify();
        StepVerifier.create(check(declare("wf-2", workflow(sub("x", "wf-fantome"))))).expectError(InternalException.class).verify();
    }

    @Test
    @DisplayName("cycles refused: a → b → a, and a workflow that would target itself through a detour")
    void cycles() {
        allow(CommonActions.PROJECT, "project-1", CommonActions.RUN_CREATE);
        declare("wf-b", workflow(sub("vers-a", "wf-a")));
        Workflow a = declare("wf-a", workflow(sub("vers-b", "wf-b")));
        StepVerifier.create(check(a)).expectErrorSatisfies(e -> org.assertj.core.api.Assertions.assertThat(e)
                .hasMessageContaining("cycle")).verify();
        // b → c → b: a cycle below the root too.
        declare("wf-c", workflow(sub("vers-b", "wf-b2")));
        declare("wf-b2", workflow(sub("vers-c", "wf-c")));
        StepVerifier.create(check(declare("wf-r", workflow(sub("x", "wf-b2"))))).expectError(InternalException.class).verify();
        // A diamond (r → x, r → y, x → z, y → z) is not a cycle.
        declare("wf-z", workflow(job("z")));
        declare("wf-x", workflow(sub("z", "wf-z")));
        declare("wf-y", workflow(sub("z", "wf-z")));
        StepVerifier.create(check(declare("wf-l", workflow(sub("x", "wf-x"), sub("y", "wf-y"))))).verifyComplete();
    }

    @Test
    @DisplayName("at most MAX_NESTING levels of sub-workflows")
    void depth() {
        allow(CommonActions.PROJECT, "project-1", CommonActions.RUN_CREATE);
        declare("wf-n0", workflow(job("feuille")));
        for (int i = 1; i <= WorkflowDag.MAX_NESTING + 1; i++) {
            declare("wf-n" + i, workflow(sub("s", "wf-n" + (i - 1))));
        }
        StepVerifier.create(check(this.workflows.get("wf-n" + WorkflowDag.MAX_NESTING))).verifyComplete();
        StepVerifier.create(check(this.workflows.get("wf-n" + (WorkflowDag.MAX_NESTING + 1))))
                .expectErrorSatisfies(e -> org.assertj.core.api.Assertions.assertThat(e).hasMessageContaining("nested")).verify();
    }

    @Test
    @DisplayName("script: /run/create on the PROJECT required (a permission on the workflow alone is not enough)")
    void scriptRequiresTheProject() {
        Workflow wf = declare("wf-1", workflow(script("s", "echo")));
        allow(CommonActions.WORKFLOW, "wf-1", CommonActions.RUN_CREATE);
        StepVerifier.create(check(wf)).expectErrorSatisfies(e -> org.assertj.core.api.Assertions.assertThat(e)
                .hasMessageContaining("/run/create on the project")).verify();
        allow(CommonActions.PROJECT, "project-1", CommonActions.RUN_CREATE);
        StepVerifier.create(check(wf)).verifyComplete();
    }

    @Test
    @DisplayName("AT LAUNCH: permissions removed on the sub-workflow since it was written → refused, and nothing is handed to the engine")
    void permissionsDeniedAtLaunch() {
        declare("wf-child", workflow(job("e1")));
        declare("wf-1", workflow(sub("child", "wf-child")));
        WorkflowRun run = new WorkflowRun();
        run.setInfrastructureId("infra-1");
        StepVerifier.create(this.manager.createRunForWorkflow(this.tenant, "wf-1", run)
                        .contextWrite(ReactiveSecurityContextHolder.withAuthentication(SystemAuthentications.system("energie-demo", null))))
                .expectErrorSatisfies(e -> org.assertj.core.api.Assertions.assertThat(e).isInstanceOf(InternalException.class)
                        .hasMessageContaining("wf-child"))
                .verify();
        Mockito.verify(this.scheduler, Mockito.never()).run(any(), any(), any());

        allow(CommonActions.PROJECT, "project-1", CommonActions.RUN_CREATE);
        WorkflowRun second = new WorkflowRun();
        second.setInfrastructureId("infra-1");
        StepVerifier.create(this.manager.createRunForWorkflow(this.tenant, "wf-1", second)
                        .contextWrite(ReactiveSecurityContextHolder.withAuthentication(SystemAuthentications.system("energie-demo", null))))
                .expectNextCount(1)
                .verifyComplete();
        Mockito.verify(this.scheduler).run(any(), any(), any());
    }
}
