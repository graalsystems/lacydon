package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.*;
import graal.systems.system.adapter.ActivityRepositoryAdapter;
import graal.systems.system.adapter.ExperimentRepositoryAdapter;
import graal.systems.system.adapter.SearchOperationAdapter;
import graal.systems.system.port.ExperimentManagerInputPort;
import graal.systems.system.port.QuotaManagerInputPort;
import graal.systems.security.rbac.AbstractRbacService;
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.CommonRoles;
import graal.systems.security.rbac.RbacService;
import graal.systems.security.rbac.Scope;
import graal.systems.core.*;
import graal.systems.core.date.InstantFactory;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class ExperimentManager implements ExperimentManagerInputPort {

    private final ExperimentRepositoryAdapter experimentRepositoryAdapter;
    private final InstantFactory instantFactory;
    private final SearchOperationAdapter searchOperationAdapter;
    private final QuotaManagerInputPort quotaManagerInputPort;
    private final ActivityRepositoryAdapter activityRepositoryAdapter;
    private final RbacService rbacService;

    @Override
    public Mono<Page<Experiment>> findExperiments(Tenant tenant, Project project, Pageable pageable, Optional<String> name) {
        return this.experimentRepositoryAdapter.findExperiments(tenant, project, pageable, name)
                .flatMap(i -> Flux.fromIterable(i.getContent())
                        .filterWhen(b -> this.rbacService.hasAnyPermissions(tenant,
                                List.of(
                                        Scope.of(CommonActions.EXPERIMENT, b.getId(), CommonActions.EXPERIMENT_READ),
                                        Scope.of(CommonActions.PROJECT, project.getId(), CommonActions.EXPERIMENT_READ)
                                )))
                        .collectList()
                        .map(r -> new PageImpl<>(r, i.getPageable(), i.getTotalElements())));
    }


    @Override
    public Mono<Experiment> updateExperiment(Tenant tenant, Project project, Experiment oldExperiment, Experiment newExperiment) {
        newExperiment.setUpdated(this.instantFactory.now());
        return this.rbacService.doIfAnyPermissions(tenant,
                List.of(
                        Scope.of(CommonActions.EXPERIMENT, newExperiment.getId(), CommonActions.EXPERIMENT_EDIT),
                        Scope.of(CommonActions.PROJECT, project.getId(), CommonActions.EXPERIMENT_EDIT)
                ),
                this.experimentRepositoryAdapter.updateExperiment(tenant, project, newExperiment)
                        .flatMap(r -> ReactiveSecurityContextHolder.getContext()
                                .map(SecurityContext::getAuthentication)
                                .flatMap(a -> {
                                    InternalAuthentication authentication = (InternalAuthentication) a;
                                    if (AuthenticationType.USER.equals(authentication.getType())) {
                                        return this.activityRepositoryAdapter.updateExperiment(tenant, authentication.getUser(), project, oldExperiment, newExperiment)
                                                .thenReturn(r);
                                    }
                                    return Mono.just(r);
                                })
                                .onErrorResume(e -> Mono.just(r)))
        );
    }

    @Override
    public Mono<Experiment> deleteExperimentById(Tenant tenant, Project project, String id) {
        return this.rbacService.doIfAnyPermissions(tenant,
                List.of(
                        Scope.of(CommonActions.EXPERIMENT, id, CommonActions.EXPERIMENT_DELETE),
                        Scope.of(CommonActions.PROJECT, project.getId(), CommonActions.EXPERIMENT_DELETE)
                ),
                this.experimentRepositoryAdapter.findExperimentById(tenant, project, id)
                        .flatMap(experiment -> this.experimentRepositoryAdapter.deleteExperiment(tenant, project, experiment)
                                // Mono<Void> : `then`, pas `flatMap` — un Mono<Void> n'émet rien, le flatMap ne
                                // s'exécutait jamais et la suppression n'entrait pas au fil d'activité du projet
                                // (balayage du 2026-10-25). L'activité reste facultative : son échec ne fait pas
                                // échouer la suppression.
                                .then(ReactiveSecurityContextHolder.getContext()
                                        .map(SecurityContext::getAuthentication)
                                        .flatMap(a -> {
                                            InternalAuthentication authentication = (InternalAuthentication) a;
                                            if (AuthenticationType.USER.equals(authentication.getType())) {
                                                return this.activityRepositoryAdapter.deleteExperiment(tenant, authentication.getUser(), project, experiment);
                                            }
                                            return Mono.<Void>empty();
                                        })
                                        .onErrorResume(e -> Mono.empty()))
                                .then(this.searchOperationAdapter.delete(tenant, experiment))
                                .then(this.quotaManagerInputPort.incrementOrDecrementValueForQuota(tenant, Quotas.EXPERIMENTS_MAX, -1))
                                .thenReturn(experiment)
                        ))
                // Dette 17 : les affectations portées par la ressource partent avec elle.
                .flatMap(deleted -> this.rbacService.forgetResource(tenant, CommonActions.EXPERIMENT, deleted.getId()).thenReturn(deleted));
    }

    @Override
    public Mono<Experiment> findExperimentById(Tenant tenant, Project project, String id) {
        return this.rbacService.doIfAnyPermissions(tenant,
                List.of(
                        Scope.of(CommonActions.PROJECT, project.getId(), CommonActions.EXPERIMENT_READ),
                        Scope.of(CommonActions.EXPERIMENT, id, CommonActions.EXPERIMENT_READ)
                ),
                this.experimentRepositoryAdapter.findExperimentById(tenant, project, id)
        );
    }

    /**
     * L'appelant, propriétaire de l'expérience : l'utilisateur, ou le client ({@code azp}) d'un jeton machine.
     *
     * <p>Prod, 2026-10-30 (trace c5b8cc0f0564cafd6a25e3996f1b7021) : {@code .map(a -> a.getUser())} rendait
     * {@code null} pour un jeton CLIENT ({@code user == null}) et Reactor levait « The mapper returned a null
     * value » : 500 au {@code POST /projects/{p}/experiments}. Le propriétaire d'un jeton machine est son
     * client, comme pour les workflows ({@code WorkflowManager}) et l'affectation EXPERIMENT_OWNER
     * ({@code assignForCurrentUser}). Sans principal identifiable : 401/403 nommé, plus un 500.</p>
     */
    static Mono<String> callerId() {
        return ReactiveSecurityContextHolder.getContext()
                .map(SecurityContext::getAuthentication)
                .filter(InternalAuthentication.class::isInstance)
                .mapNotNull(a -> AbstractRbacService.principalIdOf((InternalAuthentication) a))
                .switchIfEmpty(Mono.error(() -> SharedErrorCodes.G_UNAUTHORIZED.wrapAsException()));
    }

    @Override
    public Mono<Experiment> createExperiment(Tenant tenant, Project project, Experiment experiment) {
        return callerId()
                .flatMap(owner ->
                        this.rbacService.doIfAnyPermissions(tenant,
                                List.of(
                                        Scope.of(CommonActions.PROJECT, project.getId(), CommonActions.EXPERIMENT_CREATE)
                                ),
                                this.quotaManagerInputPort.canUpdateQuota(tenant, Quotas.EXPERIMENTS_MAX, 1)
                                        .flatMap(b -> {
                                            if (b.getT1()) {
                                                Instant now = this.instantFactory.now();
                                                experiment.setUpdated(now);
                                                experiment.setCreated(now);
                                                experiment.setOwner(owner);
                                                if (experiment.getMetadata() == null) {
                                                    experiment.setMetadata(new Metadata());
                                                }
                                                experiment.setId(UUID.randomUUID().toString());

                                                return this.experimentRepositoryAdapter.createExperiment(tenant, project, experiment)
                                                        .onErrorStop()
                                                        .flatMap(r -> ReactiveSecurityContextHolder.getContext()
                                                                .map(SecurityContext::getAuthentication)
                                                                .flatMap(a -> {
                                                                    InternalAuthentication authentication = (InternalAuthentication) a;
                                                                    if (AuthenticationType.USER.equals(authentication.getType())) {
                                                                        return this.activityRepositoryAdapter.createExperiment(tenant, authentication.getUser(), project, r)
                                                                                .thenReturn(r);
                                                                    }
                                                                    return Mono.just(r);
                                                                })
                                                                .onErrorResume(e -> Mono.just(r)))
                                                        .flatMap(p -> this.searchOperationAdapter.save(tenant, p).thenReturn(p));
                                            }
                                            return Mono.error(StandardErrorCodes.QUOTA_EXCEEDED.wrapAsException("experiments", b.getT2(), b.getT3(), b.getT4()));
                                        })
                                        .flatMap(p -> this.rbacService.assignForCurrentUser(tenant, CommonRoles.EXPERIMENT_OWNER, CommonActions.EXPERIMENT, p.getId()).thenReturn(p))
                        ));
    }

    @Override
    public Mono<ExperimentRun> findExperimentRunById(Tenant tenant, Project project, Experiment experiment, String id) {
        return this.rbacService.doIfAnyPermissions(tenant,
                List.of(
                        // F7.1 (2026-10-10) : LIRE un run exigeait le droit d'ÉCRITURE (`EXPERIMENT_WRITE`) ;
                        // un Project Reader voyait la liste des runs mais pas leur détail.
                        Scope.of(CommonActions.PROJECT, project.getId(), CommonActions.EXPERIMENT_READ),
                        Scope.of(CommonActions.EXPERIMENT, experiment.getId(), CommonActions.EXPERIMENT_READ)
                ),
                this.experimentRepositoryAdapter.findExperimentRunById(tenant, project, experiment, id)
        );
    }

    @Override
    public Mono<ExperimentRun> deleteExperimentRunById(Tenant tenant, Project project, Experiment experiment, String id) {
        return this.rbacService.doIfAnyPermissions(tenant,
                List.of(
                        Scope.of(CommonActions.EXPERIMENT, experiment.getId(), CommonActions.EXPERIMENT_EDIT),
                        Scope.of(CommonActions.PROJECT, project.getId(), CommonActions.EXPERIMENT_EDIT)
                ),
                this.experimentRepositoryAdapter.findExperimentRunById(tenant, project, experiment, id)
                        .flatMap(run -> this.experimentRepositoryAdapter.deleteExperimentRunById(tenant, project, experiment, id)
                                .then(this.searchOperationAdapter.delete(tenant, run))
                                .thenReturn(run)
                        ));
    }

    @Override
    public Mono<ExperimentRun> createRunForExperiment(Tenant tenant, Project project, Experiment experiment, ExperimentRun run) {
        return this.rbacService.doIfAnyPermissions(tenant,
                List.of(
                        Scope.of(CommonActions.PROJECT, project.getId(), CommonActions.EXPERIMENT_EDIT),
                        Scope.of(CommonActions.PROJECT, project.getId(), CommonActions.EXPERIMENT_EDIT)
                ),
                this.quotaManagerInputPort.canUpdateQuota(tenant, Quotas.EXPERIMENTRUNS_MAX, 1)
                        .flatMap(b -> {
                            if (b.getT1()) {

                                Instant now = this.instantFactory.now();
                                run.setUpdate(now);
                                run.setStart(now);
                                if (run.getMetadata() == null) {
                                    run.setMetadata(new Metadata());
                                }
                                run.setId(UUID.randomUUID().toString());
                                run.setExperimentId(experiment.getId());
                                run.setProjectId(project.getId());
                                run.setStatus("RUNNING");
                                run.setArtifactUri("mlflow_artifact:/" + project.getId() + "/" + experiment.getId() + "/" + run.getId() + "/");

                                return this.experimentRepositoryAdapter.createRunForExperiment(tenant, project, experiment, run);
                            }
                            return Mono.error(StandardErrorCodes.QUOTA_EXCEEDED.wrapAsException("experiment runs", b.getT2(), b.getT3(), b.getT4()));
                        })
                        .flatMap(p -> this.rbacService.assignForCurrentUser(tenant, CommonRoles.EXPERIMENT_OWNER, CommonActions.EXPERIMENT, p.getId()).thenReturn(p))
        );
    }

    @Override
    public Mono<ExperimentRun> updateExperimentRun(Tenant tenant, Project project, ExperimentRun oldRun, ExperimentRun newRun) {
        newRun.setUpdate(this.instantFactory.now());
        // Terminer un run (FINISHED, FAILED, KILLED) sans dire quand : maintenant, comme le
        // `set_terminated` du client MLflow (prod, 2026-10-30 : un run fini restait sans fin).
        if (newRun.getEnd() == null && isTerminal(newRun.getStatus())) {
            newRun.setEnd(newRun.getUpdate());
        }
        return this.rbacService.doIfAnyPermissions(tenant,
                List.of(
                        Scope.of(CommonActions.EXPERIMENT, newRun.getExperimentId(), CommonActions.EXPERIMENT_EDIT),
                        Scope.of(CommonActions.PROJECT, project.getId(), CommonActions.EXPERIMENT_EDIT)
                ),
                this.experimentRepositoryAdapter.updateExperimentRun(tenant, project, newRun)
        );
    }

    @Override
    public Mono<Experiment> findExperimentByRunId(Tenant tenant, Project project, String runId) {
        return
                this.experimentRepositoryAdapter.findExperimentByRunId(tenant, project, runId)
                        .filterWhen(b -> this.rbacService.hasAnyPermissions(tenant,
                                List.of(
                                        Scope.of(CommonActions.EXPERIMENT, b.getId(), CommonActions.EXPERIMENT_READ),
                                        Scope.of(CommonActions.PROJECT, project.getId(), CommonActions.EXPERIMENT_READ)
                                )))
                ;
    }

    @Override
    public Mono<Page<ExperimentRun>> findRunsForExperiment(Tenant tenant, Project project, Experiment experiment, Pageable pageable) {
        return this.experimentRepositoryAdapter.findRunsForExperiment(tenant, project, experiment, pageable)
                .flatMap(i -> Flux.fromIterable(i.getContent())
                        .filterWhen(b -> this.rbacService.hasAnyPermissions(tenant,
                                List.of(
                                        Scope.of(CommonActions.EXPERIMENT, b.getId(), CommonActions.EXPERIMENT_READ),
                                        Scope.of(CommonActions.PROJECT, project.getId(), CommonActions.EXPERIMENT_READ)
                                )))
                        .collectList()
                        .map(r -> new PageImpl<>(r, i.getPageable(), i.getTotalElements())));
    }

    @Override
    public Mono<RunMetric> logRunMetric(Tenant tenant, Project project, Experiment experiment, ExperimentRun run, RunMetric runMetric) {
        return this.rbacService.doIfAnyPermissions(tenant,
                List.of(
                        Scope.of(CommonActions.EXPERIMENT, run.getExperimentId(), CommonActions.EXPERIMENT_EDIT),
                        Scope.of(CommonActions.PROJECT, project.getId(), CommonActions.EXPERIMENT_EDIT)
                ),
                this.experimentRepositoryAdapter.logRunMetric(tenant, project, experiment, run, runMetric)
        );
    }

    @Override
    public Flux<RunMetric> getRunMetrics(Tenant tenant, Project project, Experiment exp, ExperimentRun run) {
        return this.rbacService.doIfAnyPermissions(tenant,
                List.of(
                        Scope.of(CommonActions.EXPERIMENT, exp.getId(), CommonActions.EXPERIMENT_READ),
                        Scope.of(CommonActions.PROJECT, project.getId(), CommonActions.EXPERIMENT_READ)
                ),
                this.experimentRepositoryAdapter.getRunMetrics(tenant, project, exp, run)
        );
    }
    
    @Override
    public Mono<RunParam> logRunParam(Tenant tenant, Project project, Experiment experiment, ExperimentRun run, RunParam runParam) {
        return this.rbacService.doIfAnyPermissions(tenant,
                List.of(
                        Scope.of(CommonActions.EXPERIMENT, run.getExperimentId(), CommonActions.EXPERIMENT_EDIT),
                        Scope.of(CommonActions.PROJECT, project.getId(), CommonActions.EXPERIMENT_EDIT)
                ),
                this.experimentRepositoryAdapter.logRunParam(tenant, project, experiment, run, runParam)
        );
    }

    @Override
    public Flux<RunParam> getRunParams(Tenant tenant, Project project, Experiment exp, ExperimentRun run) {
        return this.rbacService.doIfAnyPermissions(tenant,
                List.of(
                        Scope.of(CommonActions.EXPERIMENT, exp.getId(), CommonActions.EXPERIMENT_READ),
                        Scope.of(CommonActions.PROJECT, project.getId(), CommonActions.EXPERIMENT_READ)
                ),
                this.experimentRepositoryAdapter.getRunParams(tenant, project, exp, run)
        );
    }
    
    @Override
    public Flux<RunMetric> getExperimentMetrics(Tenant tenant, Project project, Experiment exp) {
        return this.rbacService.doIfAnyPermissions(tenant,
                List.of(
                        Scope.of(CommonActions.EXPERIMENT, exp.getId(), CommonActions.EXPERIMENT_READ),
                        Scope.of(CommonActions.PROJECT, project.getId(), CommonActions.EXPERIMENT_READ)
                ),
                this.experimentRepositoryAdapter.getExperimentMetrics(tenant, project, exp)
        );
    }

    /** Un statut de fin de run, dans le vocabulaire de MLflow ou dans celui des runs de jobs. */
    static boolean isTerminal(String status) {
        if (status == null) {
            return false;
        }
        return switch (status.trim().toUpperCase(java.util.Locale.ROOT)) {
            case "FINISHED", "FAILED", "KILLED", "COMPLETE", "COMPLETED" -> true;
            default -> false;
        };
    }
}
