// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.scheduler.planning;

import graal.systems.core.Tenant;
import graal.systems.core.date.InstantFactory;
import graal.systems.system.Project;
import graal.systems.system.Workflow;
import graal.systems.system.WorkflowRun;
import graal.systems.system.adapter.WorkflowRepositoryAdapter;
import graal.systems.system.adapter.WorkflowSchedulerAdapter;
import graal.systems.system.domain.WorkflowDag;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

/**
 * Workflows executed INSIDE graal-api (R2.3, ADR 0018), in place of {@code ArgoWorkflowSchedulerAdapter}
 * — which created per workflow a ServiceAccount AND a {@code ClusterRoleBinding} to the ClusterRole
 * {@code edit} of the whole cluster, and an Argo CR that the {@code graal-scheduler} Role does not allow.
 *
 * <p>Since 2026-10-10 (register F3.7), this adapter does no more than ACCEPT a run: it validates
 * the graph (400 {@code WORKFLOW_INVALID}; since 2026-10-19 all the step types of the contract are
 * supported), writes the run as {@code running} and wakes up the engine. The execution itself is that of
 * {@link WorkflowEngine}, which re-reads its state FROM THE DATABASE at each tick: a graal-api restart no
 * longer freezes a workflow, and with two replicas only one executes it. Before, it lived in the memory of the
 * replica that had accepted the run.
 */
@Slf4j
@Service
public class InProcessWorkflowSchedulerAdapter implements WorkflowSchedulerAdapter {

    private final WorkflowRepositoryAdapter workflowRepositoryAdapter;
    private final InstantFactory instantFactory;
    private final WorkflowEngine engine;

    @Autowired
    public InProcessWorkflowSchedulerAdapter(WorkflowRepositoryAdapter workflowRepositoryAdapter,
                                             InstantFactory instantFactory, WorkflowEngine engine) {
        this.workflowRepositoryAdapter = workflowRepositoryAdapter;
        this.instantFactory = instantFactory;
        this.engine = engine;
    }

    @Override
    public Mono<WorkflowRun> run(Tenant tenant, Workflow workflow, WorkflowRun workflowRun) {
        // Validated BEFORE accepting the run: an invalid graph or an unsupported step
        // answers the caller (400 WORKFLOW_INVALID), instead of failing silently.
        return Mono.fromCallable(() -> WorkflowDag.of(workflow))
                .flatMap(dag -> {
                    workflowRun.setStatus("running");
                    workflowRun.setUpdated(this.instantFactory.now());
                    return this.workflowRepositoryAdapter.updateRun(tenant, workflow, workflowRun)
                            .flatMap(saved -> this.engine.wake(saved.getId()).thenReturn(saved));
                });
    }

    @Override
    public Mono<Void> cleanForRun(Tenant tenant, Workflow workflow, WorkflowRun workflowRun) {
        // The engine only moves `running` runs forward: once the status is written by the caller,
        // nothing more is launched. The steps IN PROGRESS are killed here.
        // The workflow says which steps are sub-workflows: their runs are stopped too.
        return this.engine.stop(tenant, workflow, workflowRun.getId())
                .onErrorResume(e -> {
                    log.warn("workflow run {}: steps in progress not stopped ({})", workflowRun.getId(), e.getMessage());
                    return Mono.empty();
                });
    }

    @Override
    public Mono<Void> cleanForWorkflow(Tenant tenant, Workflow workflow) {
        // The MANAGED bash jobs of its script steps (2026-10-19) go away with the workflow.
        return this.engine.forget(tenant, workflow)
                .onErrorResume(e -> {
                    log.warn("workflow {}: jobs of the script steps not deleted ({})", workflow.getId(), e.getMessage());
                    return Mono.empty();
                });
    }

    @Override
    public Mono<Void> cleanForProject(Tenant tenant, Project project) {
        return Mono.empty();
    }
}
