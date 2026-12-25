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
import graal.systems.system.Trigger;
import graal.systems.system.adapter.TriggerRepositoryAdapter;
import graal.systems.system.port.TriggerManagerInputPort;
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
 *   <li>The WRITE permission in the project ({@code PROJECT_EDIT}) is checked BEFORE reading the body and
 *   before searching by name: a caller without permission cannot tell "exists" from "does not exist".</li>
 *   <li>The name in the path is authoritative: a body carrying another one is refused
 *   ({@code APPLY_NAME_MISMATCH}); a body without a name takes the one in the path.</li>
 *   <li>Several objects with the same name in the project: {@code APPLY_AMBIGUOUS_NAME} refusal (we do not
 *   guess which one to overwrite). For jobs, only those of scope {@code user} count ({@code system} jobs are
 *   internal).</li>
 *   <li>Creation and update are delegated to the managers: validations, quotas, {@code UserLabels.verify},
 *   {@code JOB_EDIT}/{@code WORKFLOW_EDIT} permissions of the update. No secret passes through: a connection
 *   only carries the {@code secretId} reference.</li>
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
    private final TriggerManagerInputPort triggers;
    private final TriggerRepositoryAdapter triggerRepositoryAdapter;

    private Mono<Void> checkName(String pathName, String bodyName) {
        if (pathName == null || pathName.isBlank()) {
            return Mono.error(StandardErrorCodes.MISSING_PARAMETER.wrapAsException("name"));
        }
        if (bodyName != null && !bodyName.isBlank() && !bodyName.equals(pathName)) {
            return Mono.error(StandardErrorCodes.APPLY_NAME_MISMATCH.wrapAsException(bodyName, pathName));
        }
        return Mono.empty();
    }

    /** Zero: create; one: update; several: ambiguous. */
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
                                // Identity, attachment and history do not apply: they remain those of the existing object.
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
                // The workflow manager does not check labels: apply does it, as for a job.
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

    @Override
    public Mono<Applied<Trigger>> applyTrigger(Tenant tenant, Project project, String name, Mono<Trigger> body) {
        return gated(tenant, project, body
                .switchIfEmpty(Mono.error(StandardErrorCodes.MISSING_PARAMETER.wrapAsException("body")))
                .flatMap(t -> checkName(name, t.getName()).thenReturn(t))
                .flatMap(t -> {
                    t.setName(name);
                    Flux<Trigger> same = this.triggerRepositoryAdapter.findByProject(tenant, project.getId())
                            .filter(x -> Objects.equals(x.getName(), name));
                    return apply("trigger", name, same,
                            old -> {
                                // An update keeps the type of the row: a body of another one would be silently ignored.
                                if (t.getType() != null && !t.getType().equals(old.getType())) {
                                    return Mono.error(StandardErrorCodes.TRIGGER_INVALID.wrapAsException("type can not be changed"));
                                }
                                if (t.getEnabled() == null) {
                                    t.setEnabled(old.getEnabled());
                                }
                                return this.triggers.updateTrigger(tenant, old, t);
                            },
                            Mono.defer(() -> this.triggers.createTrigger(tenant, project.getId(), t)));
                }));
    }
}
