// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.domain;

import java.util.stream.Stream;
import graal.systems.security.rbac.GrantedResources;
import graal.systems.security.rbac.ReadableRows;
import graal.systems.core.Tenant;
import graal.systems.core.date.DefaultInstantFactory;
import graal.systems.security.rbac.RbacService;
import graal.systems.security.rbac.Scope;
import graal.systems.system.Workflow;
import graal.systems.system.adapter.WorkflowRepositoryAdapter;
import graal.systems.system.adapter.WorkflowSchedulerAdapter;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;

/**
 * Reading a workflow: the permission counts on the workflow OR on its project (2026-12-11). Before, only an
 * assignment on the workflow itself counted: a Project Owner saw their project's jobs, not its workflows.
 */
class WorkflowReadProjectTest {

    private static Workflow workflow(String id, String project) {
        Workflow w = new Workflow();
        w.setId(id);
        w.setProjectId(project);
        return w;
    }

    /** An RBAC that only grants {@code /workflow/read} on project {@code project-1}. */
    @SuppressWarnings("unchecked")
    private static RbacService projectOneOnly() {
        RbacService rbac = Mockito.mock(RbacService.class);
        java.util.function.Predicate<List<Scope>> granted = scopes -> scopes.stream().anyMatch(s ->
                "project".equals(s.getType()) && "project-1".equals(s.getId()) && "/workflow/read".equals(s.getPermission()));
        Mockito.when(rbac.hasAnyPermissions(any(Tenant.class), anyList()))
                .thenAnswer(i -> Mono.just(granted.test(i.getArgument(1))));
        Mockito.when(rbac.doIfAnyPermissions(any(Tenant.class), anyList(), any(Mono.class)))
                .thenAnswer(i -> granted.test(i.getArgument(1)) ? i.getArgument(2) : Mono.error(new IllegalStateException("refused")));
        Mockito.when(rbac.grantedResources(any(Tenant.class), any(), any()))
                .thenAnswer(i -> Mono.just("project".equals(i.getArgument(1)) && "/workflow/read".equals(i.getArgument(2))
                        ? GrantedResources.of(List.of("project-1")) : GrantedResources.NONE));
        return rbac;
    }

    private static WorkflowManager manager(WorkflowRepositoryAdapter workflows, RbacService rbac) {
        return new WorkflowManager(workflows, Mockito.mock(WorkflowSchedulerAdapter.class), new DefaultInstantFactory(), null, null,
                rbac, null, null, null, null, null, null);
    }

    @Test
    @DisplayName("the list returns the workflows of the project on which one has /workflow/read, and only those")
    void listByProject() {
        WorkflowRepositoryAdapter workflows = Mockito.mock(WorkflowRepositoryAdapter.class);
        // The adapter keeps the rows it is told to keep, as its query does.
        Mockito.when(workflows.findWorkflows(any(), any(), any())).thenAnswer(i -> {
            ReadableRows readable = i.getArgument(2);
            return Mono.just(new PageImpl<>(Stream.of(workflow("wf-1", "project-1"), workflow("wf-2", "project-2"))
                    .filter(w -> readable.covers(w.getId(), w.getProjectId()))
                    .toList(), i.getArgument(1), 1));
        });
        StepVerifier.create(manager(workflows, projectOneOnly()).findWorkflows(new Tenant(), PageRequest.of(0, 10)))
                .assertNext(p -> assertThat(p.getContent()).extracting(Workflow::getId).containsExactly("wf-1"))
                .verifyComplete();
    }

    @Test
    @DisplayName("a workflow is read by its id with the permission on its project; that of another project is refused")
    void readById() {
        WorkflowRepositoryAdapter workflows = Mockito.mock(WorkflowRepositoryAdapter.class);
        Mockito.when(workflows.findWorkflowById(any(), eq("wf-1"))).thenReturn(Mono.just(workflow("wf-1", "project-1")));
        Mockito.when(workflows.findWorkflowById(any(), eq("wf-2"))).thenReturn(Mono.just(workflow("wf-2", "project-2")));
        WorkflowManager manager = manager(workflows, projectOneOnly());
        StepVerifier.create(manager.findWorkflowById(new Tenant(), "wf-1")).expectNextCount(1).verifyComplete();
        StepVerifier.create(manager.findWorkflowById(new Tenant(), "wf-2")).expectError().verify();
    }

    @Test
    @DisplayName("batch read follows the same rule")
    void readByBatch() {
        WorkflowRepositoryAdapter workflows = Mockito.mock(WorkflowRepositoryAdapter.class);
        Mockito.when(workflows.findWorkflowsByIds(any(), anyList()))
                .thenReturn(Flux.just(workflow("wf-1", "project-1"), workflow("wf-2", "project-2")));
        StepVerifier.create(manager(workflows, projectOneOnly()).findWorkflowsByIds(new Tenant(), List.of("wf-1", "wf-2"))
                        .map(Workflow::getId).collectList())
                .assertNext(ids -> assertThat(ids).containsExactly("wf-1"))
                .verifyComplete();
    }

    @Test
    @DisplayName("reading the project's workflows is not enough to delete one of their runs (2026-12-11)")
    void aReaderDoesNotDeleteARun() {
        WorkflowRepositoryAdapter workflows = Mockito.mock(WorkflowRepositoryAdapter.class);
        WorkflowSchedulerAdapter scheduler = Mockito.mock(WorkflowSchedulerAdapter.class);
        Mockito.when(workflows.findWorkflowById(any(), eq("wf-1"))).thenReturn(Mono.just(workflow("wf-1", "project-1")));
        Mockito.when(workflows.findRunByWorkflowIdAndRunId(any(), eq("wf-1"), eq("r1"))).thenReturn(Mono.just(new graal.systems.system.WorkflowRun()));
        WorkflowManager manager = new WorkflowManager(workflows, scheduler, new DefaultInstantFactory(), null, null,
                projectOneOnly(), null, null, null, null, null, null);
        StepVerifier.create(manager.deleteRunByWorkflowIdAndRunId(new Tenant(), "wf-1", "r1")).expectError().verify();
        Mockito.verify(scheduler, Mockito.never()).cleanForRun(any(), any(), any());
        Mockito.verify(workflows, Mockito.never()).deleteRunForWorkflow(any(), any(), any());
    }
}
