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
 * Les workflows exécutés DANS graal-api (R2.3, ADR 0018), à la place d'{@code ArgoWorkflowSchedulerAdapter}
 * — qui créait par workflow un ServiceAccount ET un {@code ClusterRoleBinding} vers le ClusterRole
 * {@code edit} du cluster entier, et un CR Argo que le Role {@code graal-scheduler} ne permet pas.
 *
 * <p>Depuis le 2026-10-10 (registre F3.7), cet adaptateur ne fait plus qu'ACCEPTER un run : il valide
 * le graphe (400 {@code WORKFLOW_INVALID} ; depuis le 2026-10-19 tous les types d'étape du contrat sont pris en
 * charge), écrit le run {@code running} et réveille le moteur. L'exécution elle-même est celle de
 * {@link WorkflowEngine}, qui relit son état EN BASE à chaque tic : un redémarrage de graal-api ne fige
 * plus un workflow, et à deux répliques une seule l'exécute. Avant, elle vivait dans la mémoire de la
 * réplique qui avait accepté le run.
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
        // Validé AVANT d'accepter le run : un graphe invalide ou une étape non prise en charge
        // répond à l'appelant (400 WORKFLOW_INVALID), au lieu d'échouer en silence.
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
        // Le moteur ne fait avancer que les runs `running` : une fois le statut écrit par l'appelant,
        // plus rien n'est lancé. Les étapes EN COURS sont tuées ici.
        // Le workflow dit quelles étapes sont des sous-workflows : leurs runs sont arrêtés aussi.
        return this.engine.stop(tenant, workflow, workflowRun.getId())
                .onErrorResume(e -> {
                    log.warn("workflow run {} : étapes en cours non arrêtées ({})", workflowRun.getId(), e.getMessage());
                    return Mono.empty();
                });
    }

    @Override
    public Mono<Void> cleanForWorkflow(Tenant tenant, Workflow workflow) {
        // Les jobs bash GÉRÉS de ses étapes script (2026-10-19) partent avec le workflow.
        return this.engine.forget(tenant, workflow)
                .onErrorResume(e -> {
                    log.warn("workflow {} : jobs des étapes script non supprimés ({})", workflow.getId(), e.getMessage());
                    return Mono.empty();
                });
    }

    @Override
    public Mono<Void> cleanForProject(Tenant tenant, Project project) {
        return Mono.empty();
    }
}
