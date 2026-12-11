// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.domain;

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
 * Lire un workflow : le droit compte sur le workflow OU sur son projet (2026-12-11). Avant, seule une affectation
 * sur le workflow lui-même comptait : un Project Owner voyait les jobs de son projet, pas ses workflows.
 */
class WorkflowReadProjetTest {

    private static Workflow workflow(String id, String projet) {
        Workflow w = new Workflow();
        w.setId(id);
        w.setProjectId(projet);
        return w;
    }

    /** Un RBAC qui n'accorde {@code /workflow/read} que sur le projet {@code projet-1}. */
    @SuppressWarnings("unchecked")
    private static RbacService projetUnSeulement() {
        RbacService rbac = Mockito.mock(RbacService.class);
        java.util.function.Predicate<List<Scope>> accorde = scopes -> scopes.stream().anyMatch(s ->
                "project".equals(s.getType()) && "projet-1".equals(s.getId()) && "/workflow/read".equals(s.getPermission()));
        Mockito.when(rbac.hasAnyPermissions(any(Tenant.class), anyList()))
                .thenAnswer(i -> Mono.just(accorde.test(i.getArgument(1))));
        Mockito.when(rbac.doIfAnyPermissions(any(Tenant.class), anyList(), any(Mono.class)))
                .thenAnswer(i -> accorde.test(i.getArgument(1)) ? i.getArgument(2) : Mono.error(new IllegalStateException("refusé")));
        return rbac;
    }

    private static WorkflowManager manager(WorkflowRepositoryAdapter workflows, RbacService rbac) {
        return new WorkflowManager(workflows, Mockito.mock(WorkflowSchedulerAdapter.class), new DefaultInstantFactory(), null, null,
                rbac, null, null, null, null, null, null);
    }

    @Test
    @DisplayName("la liste rend les workflows du projet sur lequel on a /workflow/read, et seulement eux")
    void listeParProjet() {
        WorkflowRepositoryAdapter workflows = Mockito.mock(WorkflowRepositoryAdapter.class);
        Mockito.when(workflows.findWorkflows(any(), any())).thenReturn(Mono.just(new PageImpl<>(
                List.of(workflow("wf-1", "projet-1"), workflow("wf-2", "projet-2")), PageRequest.of(0, 10), 2)));
        StepVerifier.create(manager(workflows, projetUnSeulement()).findWorkflows(new Tenant(), PageRequest.of(0, 10)))
                .assertNext(p -> assertThat(p.getContent()).extracting(Workflow::getId).containsExactly("wf-1"))
                .verifyComplete();
    }

    @Test
    @DisplayName("un workflow se lit par son id avec le droit sur son projet ; celui d'un autre projet est refusé")
    void lectureParId() {
        WorkflowRepositoryAdapter workflows = Mockito.mock(WorkflowRepositoryAdapter.class);
        Mockito.when(workflows.findWorkflowById(any(), eq("wf-1"))).thenReturn(Mono.just(workflow("wf-1", "projet-1")));
        Mockito.when(workflows.findWorkflowById(any(), eq("wf-2"))).thenReturn(Mono.just(workflow("wf-2", "projet-2")));
        WorkflowManager manager = manager(workflows, projetUnSeulement());
        StepVerifier.create(manager.findWorkflowById(new Tenant(), "wf-1")).expectNextCount(1).verifyComplete();
        StepVerifier.create(manager.findWorkflowById(new Tenant(), "wf-2")).expectError().verify();
    }

    @Test
    @DisplayName("la lecture par lot suit la même règle")
    void lectureParLot() {
        WorkflowRepositoryAdapter workflows = Mockito.mock(WorkflowRepositoryAdapter.class);
        Mockito.when(workflows.findWorkflowsByIds(any(), anyList()))
                .thenReturn(Flux.just(workflow("wf-1", "projet-1"), workflow("wf-2", "projet-2")));
        StepVerifier.create(manager(workflows, projetUnSeulement()).findWorkflowsByIds(new Tenant(), List.of("wf-1", "wf-2"))
                        .map(Workflow::getId).collectList())
                .assertNext(ids -> assertThat(ids).containsExactly("wf-1"))
                .verifyComplete();
    }

    @Test
    @DisplayName("lire les workflows du projet ne suffit pas pour supprimer un de leurs runs (2026-12-11)")
    void unLecteurNeSupprimePasUnRun() {
        WorkflowRepositoryAdapter workflows = Mockito.mock(WorkflowRepositoryAdapter.class);
        WorkflowSchedulerAdapter scheduler = Mockito.mock(WorkflowSchedulerAdapter.class);
        Mockito.when(workflows.findWorkflowById(any(), eq("wf-1"))).thenReturn(Mono.just(workflow("wf-1", "projet-1")));
        Mockito.when(workflows.findRunByWorkflowIdAndRunId(any(), eq("wf-1"), eq("r1"))).thenReturn(Mono.just(new graal.systems.system.WorkflowRun()));
        WorkflowManager manager = new WorkflowManager(workflows, scheduler, new DefaultInstantFactory(), null, null,
                projetUnSeulement(), null, null, null, null, null, null);
        StepVerifier.create(manager.deleteRunByWorkflowIdAndRunId(new Tenant(), "wf-1", "r1")).expectError().verify();
        Mockito.verify(scheduler, Mockito.never()).cleanForRun(any(), any(), any());
        Mockito.verify(workflows, Mockito.never()).deleteRunForWorkflow(any(), any(), any());
    }
}
