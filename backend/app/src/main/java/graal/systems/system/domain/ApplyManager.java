package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.RbacService;
import graal.systems.security.rbac.Scope;
import graal.systems.system.DataConnection;
import graal.systems.system.Job;
import graal.systems.system.Project;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.Workflow;
import graal.systems.system.adapter.JobRepositoryAdapter;
import graal.systems.system.adapter.WorkflowRepositoryAdapter;
import graal.systems.system.port.ApplyManagerInputPort;
import graal.systems.system.port.DataConnectionManagerInputPort;
import graal.systems.system.port.JobManagerInputPort;
import graal.systems.system.port.WorkflowManagerInputPort;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Objects;
import java.util.function.Function;

/**
 * {@link ApplyManagerInputPort} (lot L6, 2026-10-21).
 * <ul>
 *   <li>Le droit d'ÉCRIRE dans le projet ({@code PROJECT_EDIT}) est vérifié AVANT de lire le corps et avant de
 *   chercher par nom : un appelant sans droit ne distingue pas « existe » de « n'existe pas ».</li>
 *   <li>Le nom du chemin fait foi : un corps qui en porte un autre est refusé ({@code APPLY_NAME_MISMATCH}) ;
 *   un corps sans nom prend celui du chemin.</li>
 *   <li>Plusieurs objets du même nom dans le projet : refus {@code APPLY_AMBIGUOUS_NAME} (on ne devine pas lequel
 *   écraser). Pour les jobs, seuls ceux du périmètre {@code user} comptent (les jobs {@code system} sont internes).</li>
 *   <li>Création et mise à jour sont déléguées aux managers : validations, quotas, {@code UserLabels.verify},
 *   droits {@code JOB_EDIT}/{@code WORKFLOW_EDIT} de la mise à jour. Aucun secret ne transite : une connexion ne
 *   porte que la référence {@code secretId}.</li>
 * </ul>
 */
@Service
@RequiredArgsConstructor(onConstructor = @__({@Autowired, @Lazy}))
public class ApplyManager implements ApplyManagerInputPort {

    private final RbacService rbacService;
    private final JobManagerInputPort jobs;
    private final WorkflowManagerInputPort workflows;
    private final DataConnectionManagerInputPort connections;
    private final JobRepositoryAdapter jobRepositoryAdapter;
    private final WorkflowRepositoryAdapter workflowRepositoryAdapter;

    private Mono<Void> checkName(String pathName, String bodyName) {
        if (pathName == null || pathName.isBlank()) {
            return Mono.error(StandardErrorCodes.MISSING_PARAMETER.wrapAsException("name"));
        }
        if (bodyName != null && !bodyName.isBlank() && !bodyName.equals(pathName)) {
            return Mono.error(StandardErrorCodes.APPLY_NAME_MISMATCH.wrapAsException(bodyName, pathName));
        }
        return Mono.empty();
    }

    /** Zéro : créer ; un : mettre à jour ; plusieurs : ambigu. */
    private <T> Mono<Applied<T>> apply(String kind, String name, Flux<T> existing, Function<T, Mono<T>> update, Mono<T> create) {
        return existing.collectList().flatMap(list -> {
            if (list.size() > 1) {
                return Mono.error(StandardErrorCodes.APPLY_AMBIGUOUS_NAME.wrapAsException(kind, name, list.size()));
            }
            if (list.isEmpty()) {
                return create.map(v -> new Applied<>(v, true));
            }
            return update.apply(list.get(0)).map(v -> new Applied<>(v, false));
        });
    }

    private <T> Mono<T> gated(Tenant tenant, Project project, Mono<T> action) {
        return this.rbacService.doIfPermission(tenant,
                Scope.of(CommonActions.PROJECT, project.getId(), CommonActions.PROJECT_EDIT), Mono.defer(() -> action));
    }

    @Override
    public Mono<Applied<Job>> applyJob(Tenant tenant, Project project, String name, Mono<Job> body) {
        return gated(tenant, project, body
                .switchIfEmpty(Mono.error(StandardErrorCodes.MISSING_PARAMETER.wrapAsException("body")))
                .flatMap(job -> checkName(name, job.getName()).thenReturn(job))
                .flatMap(job -> {
                    job.setName(name);
                    return apply("job", name, this.jobRepositoryAdapter.findUserJobsByProjectAndName(tenant, project.getId(), name),
                            old -> {
                                // Identité, rattachement et historique ne s'appliquent pas : ils restent ceux de l'existant.
                                job.setId(old.getId());
                                job.setProjectId(old.getProjectId());
                                job.setOwner(old.getOwner());
                                job.setCreated(old.getCreated());
                                job.setScope(old.getScope());
                                return this.jobs.updateJob(tenant, old, job);
                            },
                            Mono.defer(() -> {
                                job.setScope("user");
                                return this.jobs.createJob(tenant, project, job);
                            }));
                }));
    }

    @Override
    public Mono<Applied<Workflow>> applyWorkflow(Tenant tenant, Project project, String name, Mono<Workflow> body) {
        return gated(tenant, project, body
                .switchIfEmpty(Mono.error(StandardErrorCodes.MISSING_PARAMETER.wrapAsException("body")))
                .flatMap(wf -> checkName(name, wf.getName()).thenReturn(wf))
                // Le manager de workflow ne vérifie pas les étiquettes : l'apply le fait, comme pour un job.
                .flatMap(wf -> UserLabels.verify(wf.getMetadata(), StandardErrorCodes.WORKFLOW_INVALID).thenReturn(wf))
                .flatMap(wf -> {
                    wf.setName(name);
                    return apply("workflow", name, this.workflowRepositoryAdapter.findWorkflowsByProjectAndName(tenant, project.getId(), name),
                            old -> this.workflows.updateWorkflow(tenant, old, wf),
                            Mono.defer(() -> this.workflows.createWorkflow(tenant, project, wf)));
                }));
    }

    @Override
    public Mono<Applied<DataConnection>> applyConnection(Tenant tenant, Project project, String name, Mono<DataConnection> body) {
        return gated(tenant, project, body
                .switchIfEmpty(Mono.error(StandardErrorCodes.MISSING_PARAMETER.wrapAsException("body")))
                .flatMap(c -> checkName(name, c.getName()).thenReturn(c))
                .flatMap(c -> {
                    c.setName(name);
                    return this.connections.internalFindConnections(tenant, project.getId())
                            .filter(x -> Objects.equals(x.getName(), name)).collectList()
                            .flatMap((List<DataConnection> same) -> {
                                if (same.size() > 1) {
                                    return Mono.error(StandardErrorCodes.APPLY_AMBIGUOUS_NAME.wrapAsException("connection", name, same.size()));
                                }
                                if (same.isEmpty()) {
                                    return this.connections.createConnection(tenant, project, Mono.just(c)).map(v -> new Applied<>(v, true));
                                }
                                return this.connections.updateConnection(tenant, project, same.get(0).getId(), old -> Mono.just(c))
                                        .map(v -> new Applied<>(v, false));
                            });
                }));
    }
}
