// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.domain;

import graal.systems.core.Tenant;
import graal.systems.core.date.DefaultInstantFactory;
import graal.systems.security.rbac.RbacService;
import graal.systems.system.Infrastructure;
import graal.systems.system.Project;
import graal.systems.system.Workflow;
import graal.systems.system.WorkflowRun;
import graal.systems.system.adapter.InfrastructureRepositoryAdapter;
import graal.systems.system.adapter.ProjectRepositoryAdapter;
import graal.systems.system.adapter.WorkflowRepositoryAdapter;
import graal.systems.system.adapter.WorkflowSchedulerAdapter;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;

/**
 * Launching a workflow: the run carries the workflow AND its project. On dev, on 2026-10-01, every
 * launch failed with a 500 because {@code createRun} read the project through
 * {@code workflowRun.getProjectId()}, never filled in.
 */
class WorkflowRunProjectTest {

    @SuppressWarnings("unchecked")
    @Test
    @DisplayName("the launched run carries the workflow's workflowId and projectId, and the project is read by its id")
    void theRunCarriesItsProject() {
        WorkflowRepositoryAdapter workflows = Mockito.mock(WorkflowRepositoryAdapter.class);
        WorkflowSchedulerAdapter scheduler = Mockito.mock(WorkflowSchedulerAdapter.class);
        RbacService rbac = Mockito.mock(RbacService.class);
        InfrastructureRepositoryAdapter infrastructures = Mockito.mock(InfrastructureRepositoryAdapter.class);
        ProjectRepositoryAdapter projects = Mockito.mock(ProjectRepositoryAdapter.class);
        Mockito.when(rbac.doIfPermission(any(Tenant.class), anyString(), anyString(), anyString(), any(Mono.class))).thenAnswer(i -> i.getArgument(4));
        Mockito.when(rbac.doIfPermission(any(Tenant.class), any(graal.systems.security.rbac.Scope.class), any(Mono.class))).thenAnswer(i -> i.getArgument(2));
        Mockito.when(rbac.doIfAnyPermissions(any(Tenant.class), anyList(), any(Mono.class))).thenAnswer(i -> i.getArgument(2));

        Workflow workflow = new Workflow();
        workflow.setId("wf-1");
        workflow.setProjectId("project-1");
        // A valid graph: since 2026-11-12 (ADR 0102 §7), launch validates the graph BEFORE writing the run.
        graal.systems.system.TimeTask waitFor = new graal.systems.system.TimeTask();
        waitFor.setName("wait");
        waitFor.setDurationSeconds(1);
        workflow.setTasks(java.util.List.of(waitFor));
        Project project = new Project();
        project.setId("project-1");
        Mockito.when(workflows.findWorkflowById(any(), eq("wf-1"))).thenReturn(Mono.just(workflow));
        Mockito.when(infrastructures.findInfrastructureById(any(), eq("infra-1"))).thenReturn(Mono.just(new Infrastructure()));
        Mockito.when(projects.findProjectById(any(), eq("project-1"))).thenReturn(Mono.just(project));
        Mockito.when(workflows.createRunForWorkflow(any(), any(), any())).thenAnswer(i -> Mono.just(i.getArgument(2)));
        Mockito.when(scheduler.run(any(), any(), any())).thenAnswer(i -> Mono.just(i.getArgument(2)));

        WorkflowManager manager = new WorkflowManager(workflows, scheduler, new DefaultInstantFactory(), null, null, rbac,
                null, infrastructures, null, null, projects, null);
        WorkflowRun run = new WorkflowRun();
        run.setInfrastructureId("infra-1");
        run.setOwner("someone-else"); // ignored: the owner is the launcher

        StepVerifier.create(manager.createRunForWorkflow(new Tenant(), "wf-1", run)
                        .contextWrite(org.springframework.security.core.context.ReactiveSecurityContextHolder.withAuthentication(
                                graal.systems.core.SystemAuthentications.system("energie-demo", null))))
                .assertNext(r -> {
                    assertThat(r.getWorkflowId()).isEqualTo("wf-1");
                    assertThat(r.getProjectId()).isEqualTo("project-1");
                    assertThat(r.getOwner()).isEqualTo(graal.systems.core.SystemAuthentications.SUBJECT);
                })
                .verifyComplete();
        Mockito.verify(projects).findProjectById(any(), eq("project-1"));
    }
}
