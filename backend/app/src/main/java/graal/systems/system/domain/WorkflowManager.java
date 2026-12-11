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
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.adapter.*;
import graal.systems.system.port.ProjectManagerInputPort;
import graal.systems.system.port.QuotaManagerInputPort;
import graal.systems.system.port.WorkflowManagerInputPort;
import graal.systems.security.rbac.AbstractRbacService;
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.CommonRoles;
import graal.systems.security.rbac.RbacService;
import graal.systems.security.rbac.Scope;
import graal.systems.core.*;
import graal.systems.core.date.InstantFactory;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class WorkflowManager implements WorkflowManagerInputPort {

    private final WorkflowRepositoryAdapter workflowRepositoryAdapter;
    private final WorkflowSchedulerAdapter workflowSchedulerAdapter;
    private final InstantFactory instantFactory;
    private final SearchOperationAdapter searchOperationAdapter;
    private final QuotaManagerInputPort quotaManagerInputPort;
    private final RbacService rbacService;
    private final ActivityRepositoryAdapter activityRepositoryAdapter;
    private final InfrastructureRepositoryAdapter infrastructureRepositoryAdapter;
    private final DeviceRepositoryAdapter deviceRepositoryAdapter;
    private final ProjectManagerInputPort projectManagerInputPort;
    private final ProjectRepositoryAdapter projectRepositoryAdapter;
    private final JobRepositoryAdapter jobRepositoryAdapter;

    /** Les secrets de signature des webhooks d'alerte (2026-10-19), comme {@code JobManager}. */
    @lombok.Setter
    @Autowired(required = false)
    @org.springframework.context.annotation.Lazy
    private graal.systems.system.domain.notifications.NotificationSecrets notificationSecrets;

    private Mono<Void> prepareNotifications(Tenant tenant, String workflowId, Notifications previous, Notifications notifications, java.util.Map<String, String> revealed) {
        graal.systems.system.domain.notifications.NotificationSecrets.strip(notifications);
        if (this.notificationSecrets == null) {
            return Mono.empty();
        }
        return this.notificationSecrets.prepare(tenant, graal.systems.system.domain.notifications.NotificationSecrets.WORKFLOW, workflowId, previous, notifications)
                .doOnNext(revealed::putAll)
                .then();
    }

    /**
     * L'échéance cron d'un workflow (2026-10-06, `feat/planification-rattrapage`) : avant, le
     * {@code schedule} d'un workflow était écrit puis lu par PERSONNE. Par CHAMP et facultatif, comme
     * {@code JobManager#deviceApiserverPolicy} : les tests construisent ce gestionnaire par position.
     */
    @lombok.Setter
    @Autowired(required = false)
    private graal.systems.system.adapter.JobScheduleRepositoryAdapter jobScheduleRepositoryAdapter;

    /** Écrit (ou retire) l'échéance du workflow, comme {@code JobManager#planify}. */
    private Mono<Workflow> planify(Tenant tenant, Workflow workflow) {
        if (this.jobScheduleRepositoryAdapter == null) {
            return Mono.just(workflow);
        }
        return JobPlanning.plan(tenant.getId(), workflow, this.instantFactory.now())
                .map(planned -> this.jobScheduleRepositoryAdapter.save(planned))
                .orElseGet(() -> this.jobScheduleRepositoryAdapter.delete(tenant.getId(), workflow.getId()))
                .thenReturn(workflow);
    }

    private Mono<Void> unplan(Tenant tenant, Workflow workflow) {
        return this.jobScheduleRepositoryAdapter == null ? Mono.empty()
                : this.jobScheduleRepositoryAdapter.delete(tenant.getId(), workflow.getId());
    }

    @Override
    public Mono<Page<Workflow>> findWorkflows(Tenant tenant, Pageable pageable) {
        return this.workflowRepositoryAdapter.findWorkflows(tenant, pageable)
                .flatMap(i -> Flux.fromIterable(i.getContent())
                        .filterWhen(b -> this.rbacService.hasAnyPermissions(tenant, readScopes(b)))
                        .collectList()
                        .map(r -> new PageImpl<>(r, i.getPageable(), i.getTotalElements())));
    }

    @Override
    public Mono<Workflow> findWorkflowById(Tenant tenant, String id) {
        // 2026-12-11 : le droit se lit sur le workflow OU sur son projet, comme pour un job. Avant, un Project Owner
        // ne voyait aucun workflow de son projet (seule une affectation sur le workflow lui-même comptait).
        return this.workflowRepositoryAdapter.findWorkflowById(tenant, id)
                .flatMap(w -> this.rbacService.doIfAnyPermissions(tenant, readScopes(w), Mono.just(w)));
    }

    @Override
    public Flux<Workflow> findWorkflowsByIds(Tenant tenant, List<String> ids) {
        return this.workflowRepositoryAdapter.findWorkflowsByIds(tenant, ids)
                .filterWhen(i -> this.rbacService.hasAnyPermissions(tenant, readScopes(i)));
    }

    /** {@code /workflow/read} sur le workflow ou sur son projet (un workflow sans projet : le workflow seul). */
    private static List<Scope> readScopes(Workflow workflow) {
        return workflow.getProjectId() == null
                ? List.of(Scope.of(CommonActions.WORKFLOW, workflow.getId(), CommonActions.WORKFLOW_READ))
                : List.of(Scope.of(CommonActions.WORKFLOW, workflow.getId(), CommonActions.WORKFLOW_READ),
                        Scope.of(CommonActions.PROJECT, workflow.getProjectId(), CommonActions.WORKFLOW_READ));
    }

    @Override
    public Mono<Workflow> createWorkflow(Tenant tenant, Project project, Workflow workflow) {
        // TODO check name of tasks: length, uniqueness, characters...
        // TODO check dependencies
        // TODO check identity
        // TODO check infrastructure
        // TODO no tasks?
        java.util.Map<String, String> revealed = new java.util.concurrent.ConcurrentHashMap<>();
        return graal.systems.system.domain.notifications.NotificationSecrets.refuseUnsupported(workflow.getNotifications()).then(JobPlanning.checkCatchUp(workflow.getSchedule(), StandardErrorCodes.WORKFLOW_INVALID))
                .then(Mono.fromRunnable(() -> WorkflowDag.checkWritable(workflow)))
                .then(
                ReactiveSecurityContextHolder.getContext())
                        .map(SecurityContext::getAuthentication)
                        .flatMap(a ->
                                this.rbacService.doIfPermission(tenant, CommonActions.TENANT, tenant.getId(), CommonActions.WORKFLOW_CREATE,
                                        // Un droit d'ECRITURE sur le projet vise (PROJECT_EDIT), en plus de WORKFLOW_CREATE sur
                                        // le locataire : un simple lecteur du projet n'y cree rien. Puis les etapes.
                                        this.rbacService.doIfPermission(tenant, CommonActions.PROJECT, project.getId(), CommonActions.PROJECT_EDIT,
                                                        SlaValidation.verify(workflow.getSla(), StandardErrorCodes.WORKFLOW_INVALID).then(checkTasks(tenant, project.getId(), null, workflow.getTasks()))
                                                                .then(ScheduleTarget.check(this.rbacService, tenant, null, workflow.getSchedule(), StandardErrorCodes.WORKFLOW_INVALID)))
                                                .then(this.quotaManagerInputPort.canUpdateQuota(tenant, Quotas.WORKFLOWS_MAX, 1))
                                                .flatMap(b -> {
                                                    if (b.getT1()) {
                                                        Instant now = this.instantFactory.now();
                                                        workflow.setUpdated(now);
                                                        workflow.setCreated(now);
                                                        if (workflow.getMetadata() == null) {
                                                            workflow.setMetadata(new Metadata());
                                                        }
                                                        workflow.setId(UUID.randomUUID().toString());
                                                        workflow.setProjectId(project.getId());

                                                        // L'identite sous laquelle les runs du workflow s'executent : la
                                                        // colonne est NOT NULL. Sans ce controle, un corps sans identity_id
                                                        // finissait en 500 au bind (mesure le 2026-10-01).
                                                        if (StringUtils.isBlank(workflow.getIdentityId())) {
                                                            return Mono.error(StandardErrorCodes.MISSING_PARAMETER.wrapAsException("identity_id"));
                                                        }

                                                        InternalAuthentication authentication = (InternalAuthentication) a;
                                                        if (AuthenticationType.USER.equals(authentication.getType())) {
                                                            workflow.setOwner(authentication.getUser().getId());
                                                        } else if (AuthenticationType.CLIENT.equals(authentication.getType())) {
                                                            // Decision du 2026-10-01 : un jeton machine PEUT creer un workflow. Le
                                                            // contrat ne porte pas d'owner : il est impose a l'appelant (azp), et un
                                                            // owner fourni qui n'est pas lui est refuse — meme regle que les jobs.
                                                            if (StringUtils.isBlank(workflow.getOwner())) {
                                                                workflow.setOwner(AbstractRbacService.principalIdOf(authentication));
                                                            }
                                                            Mono<Workflow> refused = JobManager.checkClientOwner(authentication, workflow.getOwner());
                                                            if (refused != null) {
                                                                return refused;
                                                            }
                                                        }

                                                        return prepareNotifications(tenant, workflow.getId(), null, workflow.getNotifications(), revealed)
                                                                .then(this.workflowRepositoryAdapter.createWorkflow(tenant, project, workflow))
                                                                .onErrorStop()
                                                                .flatMap(created -> planify(tenant, created))
                                                                .flatMap(created -> recordRevision(tenant, created).thenReturn(created))
                                                                .flatMap(workflow1 -> {
                                                                    try {
                                                                        return this.searchOperationAdapter.save(tenant, workflow1)
                                                                                .then(this.quotaManagerInputPort.incrementOrDecrementValueForQuota(tenant, Quotas.WORKFLOWS_MAX, 1))
                                                                                .flatMap(r -> Mono.defer(() -> {
                                                                                            if (AuthenticationType.USER.equals(authentication.getType())) {
                                                                                                return this.activityRepositoryAdapter.createWorkflow(tenant, authentication.getUser(), project, workflow)
                                                                                                        .thenReturn(r);
                                                                                            }
                                                                                            return Mono.just(r);
                                                                                        })
                                                                                        .onErrorResume(e -> Mono.just(r)))
                                                                                .thenReturn(workflow1);
                                                                    } catch (Exception e) {
                                                                        return Mono.error(e);
                                                                    }
                                                                });
                                                    }
                                                    return Mono.error(StandardErrorCodes.QUOTA_EXCEEDED.wrapAsException("workflows", b.getT2(), b.getT3(), b.getT4()));
                                                })
                                                .flatMap(p -> {
                                                    // Assign to a real user, or assign from a client app and use owner
                                                    InternalAuthentication authentication = (InternalAuthentication) a;
                                                    if (AuthenticationType.USER.equals(authentication.getType())) {
                                                        log.debug("Assign for current user {}/{}", authentication.getUser().getId(), authentication.getUser().getFirstname() + " " + authentication.getUser().getLastname());
                                                        return this.rbacService.assignForCurrentUser(tenant, CommonRoles.WORKFLOW_OWNER, CommonActions.WORKFLOW, p.getId()).thenReturn(p);
                                                    }
                                                    log.debug("Assign for owner {}", workflow.getOwner());
                                                    return this.rbacService.assign(
                                                            tenant,
                                                            CommonRoles.WORKFLOW_OWNER,
                                                            authentication.getType().toString().toLowerCase(Locale.ROOT),
                                                            workflow.getOwner(),
                                                            CommonActions.WORKFLOW,
                                                            p.getId()
                                                    ).thenReturn(p);
                                                })
                                                .map(p -> graal.systems.system.domain.notifications.NotificationSecrets.reveal(p, p.getNotifications(), revealed))
                                )
                        );
    }

    @Transactional
    @Override
    public Mono<Workflow> deleteWorkflowById(Tenant tenant, String id) {
        return this.workflowRepositoryAdapter.findWorkflowById(tenant, id)
                .flatMap(workflow ->
                        this.rbacService.doIfAnyPermissions(tenant, List.of(
                                        Scope.of(CommonActions.WORKFLOW, workflow.getId(), CommonActions.WORKFLOW_DELETE),
                                        Scope.of(CommonActions.PROJECT, workflow.getProjectId(), CommonActions.WORKFLOW_DELETE)
                                ),
                                internalDelete(tenant, workflow)
                        ))
                // Dette 17 : les affectations portées par la ressource partent avec elle.
                .flatMap(deleted -> this.rbacService.forgetResource(tenant, CommonActions.WORKFLOW, deleted.getId()).thenReturn(deleted));
    }

    private Mono<Workflow> internalDelete(Tenant tenant, Workflow workflow) {
        return this.projectRepositoryAdapter.findProjectById(tenant, workflow.getProjectId())
                .flatMap(project -> this.workflowSchedulerAdapter.cleanForWorkflow(tenant, workflow)
                        .then(this.workflowRepositoryAdapter.deleteRunForWorkflow(tenant, workflow))
                        .then(this.workflowRepositoryAdapter.deleteWorkflow(tenant, workflow))
                        .then(unplan(tenant, workflow))
                        .then(this.searchOperationAdapter.delete(tenant, workflow))
                        .then(Mono.defer(() -> this.notificationSecrets == null ? Mono.<Void>empty()
                                : this.notificationSecrets.forgetAll(tenant, graal.systems.system.domain.notifications.NotificationSecrets.WORKFLOW, workflow.getId())))
                        .then(this.quotaManagerInputPort.incrementOrDecrementValueForQuota(tenant, Quotas.WORKFLOWS_MAX, -1))
                        .thenReturn(workflow)
                        .flatMap(r -> ReactiveSecurityContextHolder.getContext()
                                .map(SecurityContext::getAuthentication)
                                .flatMap(a -> {
                                    InternalAuthentication authentication = (InternalAuthentication) a;
                                    if (AuthenticationType.USER.equals(authentication.getType())) {
                                        return this.activityRepositoryAdapter.deleteWorkflow(tenant, authentication.getUser(), project, workflow)
                                                .thenReturn(r);
                                    }
                                    return Mono.just(r);
                                })
                                .onErrorResume(e -> Mono.just(r))));
    }


    @Override
    public Mono<Workflow> updateWorkflow(Tenant tenant, Workflow old, Workflow newWorkflow) {
        // Le patch s'applique a l'objet ENTIER : un `replace /id` faisait ecrire l'UPDATE sur un
        // AUTRE workflow (droits et etapes controles sur l'ancien). L'identite, le projet, le
        // proprietaire et la date de creation restent ceux de l'ancien (revue securite du 2026-10-01).
        newWorkflow.setId(old.getId());
        newWorkflow.setProjectId(old.getProjectId());
        newWorkflow.setOwner(old.getOwner());
        newWorkflow.setIdentityId(old.getIdentityId());
        newWorkflow.setCreated(old.getCreated());
        java.util.Map<String, String> revealed = new java.util.concurrent.ConcurrentHashMap<>();
        return JobPlanning.checkCatchUp(newWorkflow.getSchedule(), StandardErrorCodes.WORKFLOW_INVALID)
                // Lot L2 : max_active_runs, délais, règles et paramètres des étapes sont bornés à l'écriture.
                .then(Mono.fromRunnable(() -> WorkflowDag.checkWritable(newWorkflow)))
                .then(this.rbacService.doIfAnyPermissions(tenant,
                List.of(
                        Scope.of(CommonActions.WORKFLOW, old.getId(), CommonActions.WORKFLOW_EDIT),
                        Scope.of(CommonActions.PROJECT, old.getProjectId(), CommonActions.WORKFLOW_EDIT)
                ),
                SlaValidation.verify(newWorkflow.getSla(), StandardErrorCodes.WORKFLOW_INVALID).then(graal.systems.system.domain.notifications.NotificationSecrets.refuseUnsupported(newWorkflow.getNotifications())).then(checkTasks(tenant, old.getProjectId(), old.getId(), newWorkflow.getTasks())).then(ScheduleTarget.check(this.rbacService, tenant, old.getSchedule(), newWorkflow.getSchedule(), StandardErrorCodes.WORKFLOW_INVALID)).then(Mono.zip(
                                Mono.just(newWorkflow),
                                this.projectManagerInputPort.findProjectById(tenant, old.getProjectId())
                        ))
                        .map(t2 -> {
                            t2.getT1().setUpdated(this.instantFactory.now());
                            return t2;
                        })
                        .flatMap(t2 -> prepareNotifications(tenant, old.getId(), old.getNotifications(), t2.getT1().getNotifications(), revealed).thenReturn(t2))
                        .flatMap(t2 -> this.workflowRepositoryAdapter.updateWorkflow(tenant, t2.getT1()).thenReturn(t2))
                        .flatMap(t2 -> recordRevision(tenant, t2.getT1()).thenReturn(t2))
                        .flatMap(t2 -> planify(tenant, t2.getT1()).thenReturn(t2))
                        .flatMap(t2 -> ReactiveSecurityContextHolder.getContext()
                                .map(SecurityContext::getAuthentication)
                                .flatMap(a -> {
                                    InternalAuthentication authentication = (InternalAuthentication) a;
                                    if (AuthenticationType.USER.equals(authentication.getType())) {
                                        return this.activityRepositoryAdapter.updateWorkflow(tenant, authentication.getUser(), t2.getT2(), old, t2.getT1())
                                                .thenReturn(t2.getT1());
                                    }
                                    return Mono.just(t2.getT1());
                                })
                                .onErrorResume(e -> Mono.just(t2.getT1())))
                        .flatMap(j -> this.searchOperationAdapter.update(tenant, j).thenReturn(j))
                        .map(j -> graal.systems.system.domain.notifications.NotificationSecrets.reveal(j, j.getNotifications(), revealed))
        ));
    }

    @Override
    public Mono<Page<Workflow>> findWorkflowsByProject(Tenant tenant, Project project, Pageable pageRequest) {
        return this.workflowRepositoryAdapter.findWorkflowsByProject(tenant, project, pageRequest)
                .flatMap(i -> Flux.fromIterable(i.getContent())
                        .filterWhen(r -> this.rbacService.hasAnyPermissions(tenant,
                                List.of(
                                        Scope.of(CommonActions.WORKFLOW, r.getId(), CommonActions.WORKFLOW_READ),
                                        Scope.of(CommonActions.PROJECT, r.getProjectId(), CommonActions.WORKFLOW_READ)
                                )))
                        .collectList()
                        .map(r -> new PageImpl<>(r, i.getPageable(), i.getTotalElements())));
    }

    @Override
    public Mono<WorkflowRun> updateRun(Tenant tenant, Workflow workflow, WorkflowRun oldWorkflowRun, WorkflowRun newWorkflowRun) {
        return this.rbacService.doIfAnyPermissions(tenant, List.of(
                Scope.of(CommonActions.WORKFLOW, workflow.getId(), CommonActions.WORKFLOW_EDIT),
                Scope.of(CommonActions.PROJECT, workflow.getProjectId(), CommonActions.WORKFLOW_DELETE)
        ), internalUpdateRun(tenant, workflow, oldWorkflowRun, newWorkflowRun));
    }

    private Mono<WorkflowRun> internalUpdateRun(Tenant tenant, Workflow workflow, WorkflowRun oldWorkflowRun, WorkflowRun newWorkflowRun) {
        Mono<WorkflowRun> res = Mono.just(newWorkflowRun);
        if (!oldWorkflowRun.getStatus().equals(newWorkflowRun.getStatus()) && JobManager.KILLED.equals(newWorkflowRun.getStatus())) {
            // Comme pour un run de job (JobManager) : « killed » une fois le ménage fait, plus « running » à jamais.
            String before = oldWorkflowRun.getStatus();
            newWorkflowRun.setStatus(before);
            res = this.workflowSchedulerAdapter.cleanForRun(tenant, workflow, newWorkflowRun)
                    .then(Mono.fromSupplier(() -> {
                        newWorkflowRun.setStatus(JobManager.statusAfterKill(before));
                        return newWorkflowRun;
                    }));
        }
        res = res.map(r -> {
            r.setUpdated(this.instantFactory.now());
            return r;
        });
        return res.flatMap(r -> this.workflowRepositoryAdapter.updateExistingRun(tenant, workflow, newWorkflowRun));
    }

    /** L'état d'exécution des runs (2026-10-10, F3.7), facultatif comme {@link #jobScheduleRepositoryAdapter}. */
    @lombok.Setter
    @Autowired(required = false)
    private graal.systems.system.adapter.WorkflowRunStepRepositoryAdapter workflowRunStepRepositoryAdapter;

    @Override
    public Flux<graal.systems.system.WorkflowRunStep> findRunSteps(Tenant tenant, String workflowId, String runId) {
        // findRunByWorkflowIdAndRunId lit le workflow SOUS RBAC (findWorkflowById) : même droit que le run.
        return this.findRunByWorkflowIdAndRunId(tenant, workflowId, runId)
                .flatMapMany(run -> this.workflowRunStepRepositoryAdapter == null ? Flux.empty()
                        : this.workflowRunStepRepositoryAdapter.findSteps(run.getId())
                        .filter(step -> tenant.getId().equals(step.tenantId())));
    }

    @Override
    public Flux<WorkflowRun> findRunsByWorkflowId(Tenant tenant, String id) {
        return this.findWorkflowById(tenant, id)
                .flatMapMany(j -> this.workflowRepositoryAdapter.findRunsByWorkflowId(tenant, j));
    }

    @Override
    public Mono<WorkflowRun> findRunByWorkflowIdAndRunId(Tenant tenant, String workflowById, String runId) {
        return this.findWorkflowById(tenant, workflowById)
                .flatMap(j -> this.workflowRepositoryAdapter.findRunByWorkflowIdAndRunId(tenant, workflowById, runId));
    }

    @Override
    public Mono<WorkflowRun> deleteRunByWorkflowIdAndRunId(Tenant tenant, String workflowById, String runId) {
        // 2026-12-11 (revue sécurité) : supprimer un run — et tuer ses pods s'il tourne — n'était protégé que par la
        // LECTURE du workflow. Il faut maintenant /workflow/edit ou /run/delete sur le workflow, ou /run/delete sur son
        // projet : un Project Reader ou un Workflow Reader lit les runs, il ne les supprime pas.
        return this.findWorkflowById(tenant, workflowById)
                .flatMap(w -> this.rbacService.doIfAnyPermissions(tenant, w.getProjectId() == null
                                ? List.of(Scope.of(CommonActions.WORKFLOW, w.getId(), CommonActions.WORKFLOW_EDIT),
                                        Scope.of(CommonActions.WORKFLOW, w.getId(), CommonActions.RUN_DELETE))
                                : List.of(Scope.of(CommonActions.WORKFLOW, w.getId(), CommonActions.WORKFLOW_EDIT),
                                        Scope.of(CommonActions.WORKFLOW, w.getId(), CommonActions.RUN_DELETE),
                                        Scope.of(CommonActions.PROJECT, w.getProjectId(), CommonActions.RUN_DELETE)),
                        Mono.just(w)))
                .flatMap(j -> this.workflowRepositoryAdapter.findRunByWorkflowIdAndRunId(tenant, workflowById, runId)
                        .flatMap(r -> this.workflowSchedulerAdapter.cleanForRun(tenant, j, r)
                                .then(this.workflowRepositoryAdapter.deleteRunForWorkflow(tenant, j, r))
                                .thenReturn(r)
                        )
                );
    }

    /*
     * Chaque etape {@link JobTask} doit viser un job EXISTANT du projet du workflow, sur lequel
     * l'APPELANT peut lancer un run ({@code RUN_CREATE} sur le job ou sur son projet : la regle de
     * {@code POST /jobs/{id}/runs}). Le runner lance ensuite les etapes sous l'identite systeme
     * ({@code InProcessWorkflowSchedulerAdapter}) : sans ce controle, qui pouvait ecrire un workflow
     * dans un projet faisait executer n'importe quel job du locataire (revue securite du 2026-10-01).
     * Une seule reponse, 400 {@code WORKFLOW_INVALID}, pour un job absent, d'un autre projet ou
     * interdit : elle ne revele pas l'existence d'un job hors de portee.
     */
    /**
     * Le contrôle des étapes qui LANCENT quelque chose (2026-10-19 : {@link ScriptTask} et
     * {@link WorkflowTask} rejoignent {@link JobTask}), à l'écriture ET au lancement, sous
     * l'autorisation de l'appelant :
     * <ul>
     *   <li>{@link JobTask} : ci-dessus ;</li>
     *   <li>{@link ScriptTask} : le script tourne comme un job bash DU PROJET, que l'appelant doit
     *   pouvoir lancer : {@code RUN_CREATE} sur le PROJET (le droit sur le seul workflow ne suffit
     *   pas — il n'y a pas de job sur lequel le porter) ;</li>
     *   <li>{@link WorkflowTask} : un workflow EXISTANT du même projet, que l'appelant peut lancer
     *   ({@code RUN_CREATE} sur le projet ou sur ce workflow, la règle de
     *   {@code POST /workflows/{id}/runs}), et dont les étapes passent RÉCURSIVEMENT ce même contrôle ;
     *   jamais de cycle ({@code workflowId} compris), au plus {@link WorkflowDag#MAX_NESTING} niveaux.</li>
     * </ul>
     *
     * @param workflowId le workflow qui porte ces étapes ({@code null} à la création)
     */
    Mono<Void> checkTasks(Tenant tenant, String projectId, String workflowId, List<Task> tasks) {
        List<String> chain = workflowId == null ? List.of() : List.of(workflowId);
        return Mono.defer(() -> checkTasks(tenant, projectId, tasks, chain, new java.util.HashMap<>()))
                .flatMap(height -> height > WorkflowDag.MAX_NESTING
                        ? Mono.error(StandardErrorCodes.WORKFLOW_INVALID.wrapAsException(
                        "sub-workflows nested on more than " + WorkflowDag.MAX_NESTING + " levels"))
                        : Mono.empty())
                .then();
    }

    /** Rend la hauteur : le nombre de niveaux de sous-workflows sous ces étapes. */
    private Mono<Integer> checkTasks(Tenant tenant, String projectId, List<Task> tasks, List<String> chain,
                                     java.util.Map<String, Integer> heights) {
        if (tasks == null || tasks.isEmpty()) {
            return Mono.just(0);
        }
        if (chain.size() > WorkflowDag.MAX_NESTING + 1) {
            return Mono.error(StandardErrorCodes.WORKFLOW_INVALID.wrapAsException(
                    "sub-workflows nested on more than " + WorkflowDag.MAX_NESTING + " levels"));
        }
        return Flux.fromIterable(tasks)
                .concatMap(task -> switch (task) {
                    case ApprovalTask approval -> checkStepRights(tenant, projectId, approval).then(checkApprovers(tenant, approval)).thenReturn(0);
                    case JobTask job -> checkJobTask(tenant, projectId, job).then(checkTarget(tenant, job)).thenReturn(0);
                    case ScriptTask script -> checkScriptTask(tenant, projectId, script).then(checkTarget(tenant, script)).thenReturn(0);
                    case WorkflowTask sub -> checkWorkflowTask(tenant, projectId, sub, chain, heights);
                    default -> checkStepRights(tenant, projectId, task).thenReturn(0);
                })
                .reduce(0, Math::max);
    }

    private Mono<Void> checkJobTask(Tenant tenant, String projectId, JobTask task) {
        if (StringUtils.isBlank(task.getRef())) {
            return Mono.error(StandardErrorCodes.WORKFLOW_INVALID.wrapAsException("task " + task.getName() + " has no job"));
        }
        return this.jobRepositoryAdapter.findJobByJobId(tenant, task.getRef())
                .filter(job -> projectId != null && projectId.equals(job.getProjectId()))
                .filterWhen(job -> this.rbacService.hasAnyPermissions(tenant, List.of(
                        Scope.of(CommonActions.PROJECT, job.getProjectId(), CommonActions.RUN_CREATE),
                        Scope.of(CommonActions.JOB, job.getId(), CommonActions.RUN_CREATE))))
                .switchIfEmpty(Mono.error(() -> StandardErrorCodes.WORKFLOW_INVALID.wrapAsException(
                        "task " + task.getName() + ": job " + task.getRef() + " is not a job of this project that the caller can run")))
                .then();
    }

    private Mono<Void> checkScriptTask(Tenant tenant, String projectId, ScriptTask task) {
        if (projectId == null) {
            return Mono.error(StandardErrorCodes.WORKFLOW_INVALID.wrapAsException("task " + task.getName() + ": no project"));
        }
        return this.rbacService.hasAnyPermissions(tenant, List.of(Scope.of(CommonActions.PROJECT, projectId, CommonActions.RUN_CREATE)))
                .filter(Boolean::booleanValue)
                .switchIfEmpty(Mono.error(() -> StandardErrorCodes.WORKFLOW_INVALID.wrapAsException(
                        "task " + task.getName() + ": a script runs as a job of the project, the caller needs /run/create on the project")))
                .then();
    }

    private Mono<Integer> checkWorkflowTask(Tenant tenant, String projectId, WorkflowTask task, List<String> chain,
                                            java.util.Map<String, Integer> heights) {
        String ref = task.getRef();
        if (StringUtils.isBlank(ref)) {
            return Mono.error(StandardErrorCodes.WORKFLOW_INVALID.wrapAsException("task " + task.getName() + " has no workflow"));
        }
        if (chain.contains(ref)) {
            return Mono.error(StandardErrorCodes.WORKFLOW_INVALID.wrapAsException(
                    "task " + task.getName() + ": workflow " + ref + " would launch itself (cycle " + String.join(" -> ", chain) + " -> " + ref + ")"));
        }
        Integer known = heights.get(ref);
        if (known != null) {
            return Mono.just(known);
        }
        List<String> next = new java.util.ArrayList<>(chain);
        next.add(ref);
        return this.workflowRepositoryAdapter.findWorkflowById(tenant, ref)
                .filter(sub -> projectId != null && projectId.equals(sub.getProjectId()))
                .filterWhen(sub -> this.rbacService.hasAnyPermissions(tenant, List.of(
                        Scope.of(CommonActions.PROJECT, sub.getProjectId(), CommonActions.RUN_CREATE),
                        Scope.of(CommonActions.WORKFLOW, sub.getId(), CommonActions.RUN_CREATE))))
                .switchIfEmpty(Mono.error(() -> StandardErrorCodes.WORKFLOW_INVALID.wrapAsException(
                        "task " + task.getName() + ": workflow " + ref + " is not a workflow of this project that the caller can run")))
                .flatMap(sub -> checkTasks(tenant, projectId, sub.getTasks(), List.copyOf(next), heights))
                .map(height -> {
                    heights.put(ref, height + 1);
                    return height + 1;
                });
    }

    /** Les connexions de données des projets (ADR 0102 : la destination d'une étape d'appel). */
    @lombok.Setter
    @Autowired(required = false)
    private graal.systems.system.adapter.DataConnectionRepositoryAdapter dataConnectionRepositoryAdapter;

    private static RuntimeException refused(Task task, String why) {
        return StandardErrorCodes.WORKFLOW_INVALID.wrapAsException("task " + task.getName() + ": " + why);
    }

    private Mono<Void> require(Tenant tenant, List<Scope> scopes, Task task, String why) {
        return this.rbacService.hasAnyPermissions(tenant, scopes)
                .filter(Boolean::booleanValue)
                .switchIfEmpty(Mono.error(() -> refused(task, why)))
                .then();
    }

    /** ADR 0102 : la cible propre d'une étape job ou script se LIT par l'appelant. */
    private Mono<Void> checkTarget(Tenant tenant, Task task) {
        if (StringUtils.isNotBlank(task.getInfrastructureId())) {
            return require(tenant, List.of(Scope.of(CommonActions.INFRASTRUCTURE, task.getInfrastructureId(), CommonActions.INFRASTRUCTURE_READ)),
                    task, "the caller cannot use infrastructure " + task.getInfrastructureId() + " (/infrastructure/read)");
        }
        if (StringUtils.isNotBlank(task.getDeviceId())) {
            return require(tenant, List.of(Scope.of(CommonActions.DEVICE, task.getDeviceId(), CommonActions.DEVICE_READ)),
                    task, "the caller cannot use device " + task.getDeviceId() + " (/device/read)");
        }
        return Mono.empty();
    }

    /** Une connexion http du projet, que l'appelant peut employer (modifier le projet). */
    private Mono<Void> checkConnection(Tenant tenant, String projectId, Task task, String connectionId) {
        if (StringUtils.isBlank(connectionId)) {
            return Mono.empty();
        }
        Mono<Void> exists = this.dataConnectionRepositoryAdapter == null ? Mono.empty()
                : this.dataConnectionRepositoryAdapter.findConnectionById(tenant, projectId, connectionId)
                .filter(c -> graal.systems.system.DataConnection.HTTP.equals(c.getType()))
                .switchIfEmpty(Mono.error(() -> refused(task, "connection " + connectionId + " is not an http connection of this project")))
                .then();
        return require(tenant, List.of(Scope.of(CommonActions.PROJECT, projectId, CommonActions.PROJECT_EDIT)), task,
                "using a connection needs /project/edit on the project").then(exists);
    }

    /** G5' : les comptes machine du locataire, pour refuser qu'un auteur en nomme un dans {@code approvers}. Facultatifs (bancs). */
    @lombok.Setter
    @Autowired(required = false)
    private graal.systems.system.adapter.ApplicationRepositoryAdapter applicationRepositoryAdapter;

    @lombok.Setter
    @Autowired(required = false)
    private graal.systems.system.adapter.IdentityRepositoryAdapter identityRepositoryAdapter;

    /**
     * G5' (2026-11-12, critère IND-8 : aucun produit ne décide une validation humaine de l'autre) : un approbateur est une
     * PERSONNE. Un id d'Application (compte machine, {@code client_credentials}) ou d'identité de job nommé dans
     * {@code approvers} est refusé — 400 {@code WORKFLOW_INVALID} qui le nomme — à l'écriture, à la validation, au
     * lancement et au rejeu (tous passent par {@link #checkTasks}). La décision refuse de toute façon un jeton machine
     * ({@link #decideStep}) : ce contrôle-ci dit à l'auteur, dès l'écriture, que sa configuration ne marchera pas.
     */
    private Mono<Void> checkApprovers(Tenant tenant, ApprovalTask approval) {
        if (approval.getApprovers() == null || approval.getApprovers().isEmpty()) {
            return Mono.empty();
        }
        return Flux.fromIterable(approval.getApprovers())
                .filter(StringUtils::isNotBlank)
                .distinct()
                .concatMap(approver -> machineAccount(tenant, approver)
                        .flatMap(kind -> Mono.<Void>error(refused(approval, "approvers: " + approver + " is " + kind
                                + " (a machine account); an approval is decided by a person, name users only"))))
                .then();
    }

    /** « an Application » ou « a job identity » si cet id en est un dans le locataire ; vide sinon. */
    private Mono<String> machineAccount(Tenant tenant, String id) {
        Mono<String> application = this.applicationRepositoryAdapter == null ? Mono.empty()
                : absentIfNotFound(this.applicationRepositoryAdapter.findApplicationById(tenant, id)).map(a -> "an Application");
        Mono<String> identity = this.identityRepositoryAdapter == null ? Mono.empty()
                : absentIfNotFound(this.identityRepositoryAdapter.findIdentityById(tenant, id)).map(i -> "a job identity");
        return application.switchIfEmpty(identity);
    }

    /** Les ponts rendent {@code *_NOT_FOUND} pour un id inconnu : c'est « pas un compte machine ». Toute autre erreur remonte. */
    private static <T> Mono<T> absentIfNotFound(Mono<T> lookup) {
        return lookup.onErrorResume(graal.systems.core.InternalException.class, e -> e.getError() != null && e.getError().getCode() != null
                && e.getError().getCode().endsWith("_NOT_FOUND") ? Mono.empty() : Mono.error(e));
    }

    private static final String LLM_USE = "/llm/use";

    /**
     * ADR 0102 : les droits d'une étape exécutée par graal-api, sous l'autorisation de l'appelant — lancer dans le
     * projet ({@code /run/create}), puis ce que l'étape emploie : connexion, passerelle LLM, endpoint, bucket, job ou
     * workflow observé.
     */
    private Mono<Void> checkStepRights(Tenant tenant, String projectId, Task task) {
        if (!WorkflowDag.external(task)) {
            return Mono.empty();
        }
        if (projectId == null) {
            return Mono.error(refused(task, "no project"));
        }
        Mono<Void> run = require(tenant, List.of(Scope.of(CommonActions.PROJECT, projectId, CommonActions.RUN_CREATE)), task,
                "a " + task.getClass().getSimpleName() + " runs in the project, the caller needs /run/create on the project");
        Mono<Void> llm = require(tenant, List.of(Scope.of(CommonActions.PROJECT, projectId, LLM_USE)), task,
                "the LLM gateway needs /llm/use on the project");
        Mono<Void> uses = switch (task) {
            case graal.systems.system.HttpTask http -> checkConnection(tenant, projectId, task, http.getConnectionId());
            case graal.systems.system.CatalogTask catalog -> checkConnection(tenant, projectId, task, catalog.getConnectionId());
            case graal.systems.system.AgentTask agent -> agent.getProvider() == null || graal.systems.system.AgentTask.LLM.equals(agent.getProvider())
                    ? llm : checkConnection(tenant, projectId, task, agent.getConnectionId());
            case graal.systems.system.InferenceTask inference -> switch (inference.getProvider() == null ? "" : inference.getProvider()) {
                case graal.systems.system.InferenceTask.ENDPOINT -> require(tenant, List.of(
                        Scope.of(CommonActions.ENDPOINT, inference.getEndpointId(), CommonActions.ENDPOINT_READ),
                        Scope.of(CommonActions.PROJECT, projectId, CommonActions.ENDPOINT_READ)), task,
                        "the caller cannot read endpoint " + inference.getEndpointId());
                case graal.systems.system.InferenceTask.LLM -> llm;
                default -> checkConnection(tenant, projectId, task, inference.getConnectionId());
            };
            case graal.systems.system.WaitTask wait -> switch (wait.getSensor() == null ? "" : wait.getSensor()) {
                case graal.systems.system.WaitTask.HTTP -> checkConnection(tenant, projectId, task, wait.getConnectionId());
                case graal.systems.system.WaitTask.OBJECT -> require(tenant, List.of(
                        Scope.of(CommonActions.BUCKET, wait.getBucketId(), CommonActions.BUCKET_READ)), task,
                        "the caller cannot read bucket " + wait.getBucketId());
                // Le droit AVANT la recherche, et un seul message : pas d'oracle d'existence (revue sécurité du 2026-11-03).
                default -> StringUtils.isNotBlank(wait.getJobId())
                        ? require(tenant, List.of(Scope.of(CommonActions.JOB, wait.getJobId(), CommonActions.JOB_READ),
                                Scope.of(CommonActions.PROJECT, projectId, CommonActions.JOB_READ)), task, "job " + wait.getJobId() + " is not a job of this project that the caller can read")
                        .then(this.jobRepositoryAdapter.findJobByJobId(tenant, wait.getJobId())
                                .filter(job -> projectId.equals(job.getProjectId()))
                                .switchIfEmpty(Mono.error(() -> refused(task, "job " + wait.getJobId() + " is not a job of this project that the caller can read")))
                                .then())
                        : require(tenant, List.of(Scope.of(CommonActions.WORKFLOW, wait.getWorkflowId(), CommonActions.WORKFLOW_READ),
                                Scope.of(CommonActions.PROJECT, projectId, CommonActions.WORKFLOW_READ)), task, "workflow " + wait.getWorkflowId() + " is not a workflow of this project that the caller can read")
                        .then(this.workflowRepositoryAdapter.findWorkflowById(tenant, wait.getWorkflowId())
                                .filter(w -> projectId.equals(w.getProjectId()))
                                .switchIfEmpty(Mono.error(() -> refused(task, "workflow " + wait.getWorkflowId() + " is not a workflow of this project that the caller can read")))
                                .then());
            };
            default -> Mono.empty();
        };
        return run.then(uses);
    }

    @Transactional
    @Override
    public Mono<WorkflowRun> createRunForWorkflow(Tenant tenant, String workflowId, WorkflowRun workflowRun) {
        Instant now = this.instantFactory.now();
        workflowRun.setUpdated(now);
        workflowRun.setCreated(now);

        log.debug("Creating WorkflowRun for workflow {}", workflowId);

        return this.findWorkflowById(tenant, workflowId)
                // Le run porte le workflow et SON projet : createRun lit le projet par
                // `workflowRun.getProjectId()`. Sans ces deux lignes, tout lancement tombait en 500
                // (« Value for parameter id must not be null », findProjectById) — mesuré sur dev le
                // 2026-10-01, au premier workflow exécuté par le runner in-process (R2.3).
                .doOnNext(workflow -> {
                    workflowRun.setWorkflowId(workflow.getId());
                    workflowRun.setProjectId(workflow.getProjectId());
                    workflowRun.setOwner(null);
                })
                // Le proprietaire du run est le LANCEUR, jamais une valeur du corps : les notifications
                // started/failed/complete partent vers lui (revue securite du 2026-10-01).
                .flatMap(workflow -> ReactiveSecurityContextHolder.getContext()
                        .mapNotNull(c -> c.getAuthentication() instanceof InternalAuthentication a ? AbstractRbacService.principalIdOf(a) : null)
                        .doOnNext(workflowRun::setOwner)
                        .thenReturn(workflow))
                // ANY, pas ALL — meme defaut que JobManager.createRunForJob : aucun role du
                // catalogue ne porte `/run/create` a la fois sur le projet et sur l'objet
                // lance, donc seul un Tenant Administrator pouvait lancer un workflow.
                .flatMap(workflow -> this.rbacService.doIfAnyPermissions(tenant,
                        List.of(
                                Scope.of(CommonActions.PROJECT, workflow.getProjectId(), CommonActions.RUN_CREATE),
                                Scope.of(CommonActions.WORKFLOW, workflow.getId(), CommonActions.RUN_CREATE)
                        ),
                        // Les etapes sont recontrolees AU LANCEMENT, sous l'autorisation du lanceur : un job
                        // deplace, supprime ou dont les droits ont change depuis l'ecriture du workflow est
                        // refuse ici, avant que le runner ne lance quoi que ce soit en systeme.
                        checkGraph(workflow)
                                .then(checkTasks(tenant, workflow.getProjectId(), workflow.getId(), workflow.getTasks()))
                                .then(Mono.defer(() -> checkRunnable(tenant, workflow, workflowRun)))
                                .then(Mono.defer(() -> createRun(tenant, workflowRun, workflow, run -> Mono.empty()))))
                );

    }

    /**
     * Le graphe, en premier contrôle d'un lancement ou d'un rejeu (ADR 0102 §7, 2026-11-12) : un workflow écrit avant
     * qu'une valeur ne soit retirée (un fournisseur d'agent) est refusé en 400 {@code WORKFLOW_INVALID} qui NOMME cette
     * valeur — pas par un contrôle d'étape qui parlerait d'autre chose — et avant qu'un run ne soit écrit. L'ordonnanceur
     * le revalide (InProcessWorkflowSchedulerAdapter).
     */
    private static Mono<Void> checkGraph(Workflow workflow) {
        return Mono.fromRunnable(() -> WorkflowDag.of(workflow));
    }

    /**
     * Lot L2 (2026-10-21) : les paramètres du run (liste « nom=valeur », bornée, jamais un Secret) et le plafond
     * {@code max_active_runs} du workflow (409 {@code workflow_concurrency}). Sous le droit de lancer, après les
     * étapes. Le contrôle est atomique ({@link WorkflowRepositoryAdapter#lockRunAdmission}).
     */
    private Mono<Void> checkRunnable(Tenant tenant, Workflow workflow, WorkflowRun workflowRun) {
        try {
            // ADR 0102 : les paramètres déclarés — défauts posés, obligatoires et types vérifiés.
            workflowRun.setParameters(graal.systems.system.domain.WorkflowInputs.apply(workflow.getInputs(), workflowRun.getParameters()));
            WorkflowDag.parametersJson(WorkflowDag.parameters(workflowRun.getParameters()));
        } catch (IllegalArgumentException e) {
            return Mono.error(StandardErrorCodes.WORKFLOW_INVALID.wrapAsException("parameters, " + e.getMessage()));
        }
        Integer max = workflow.getMaxActiveRuns();
        if (max == null) {
            return Mono.empty();
        }
        // Atomique : le verrou (par workflow, tenu jusqu'à la fin de la transaction qui insère le run) sérialise
        // « compter puis insérer » ; sans lui, deux lancements simultanés lisaient le même compte.
        return this.workflowRepositoryAdapter.lockRunAdmission(tenant, workflow.getId())
                .then(Mono.defer(() -> this.workflowRepositoryAdapter.countActiveRuns(tenant, workflow.getId())))
                .flatMap(active -> active >= max
                        ? Mono.<Void>error(StandardErrorCodes.WORKFLOW_CONCURRENCY.conflict(workflow.getId(), active, max))
                        : Mono.<Void>empty());
    }

    /**
     * Rejoue un run TERMINÉ (lot L2, 2026-10-21) : un nouveau run, {@code metadata.rerun_of} = le run d'origine,
     * mêmes cible et paramètres ; les étapes réussies sont REPRISES comme réussies (pas relancées), les autres
     * (échouées, sautées, jamais lancées) repartent. Même droit que le lancement, contrôlé avant tout le reste.
     */
    @Transactional
    @Override
    public Mono<WorkflowRun> rerunWorkflowRun(Tenant tenant, String workflowId, String runId) {
        return this.findWorkflowById(tenant, workflowId)
                .flatMap(workflow -> this.rbacService.doIfAnyPermissions(tenant,
                        List.of(
                                Scope.of(CommonActions.PROJECT, workflow.getProjectId(), CommonActions.RUN_CREATE),
                                Scope.of(CommonActions.WORKFLOW, workflow.getId(), CommonActions.RUN_CREATE)
                        ),
                        this.workflowRepositoryAdapter.findRunByWorkflowIdAndRunId(tenant, workflowId, runId)
                                .switchIfEmpty(Mono.error(new NothingWrittenException(StandardErrorCodes.RUN_NOT_FOUND.getError(runId, workflowId))))
                                .flatMap(origin -> {
                                    if (!WorkflowDag.terminal(origin.getStatus())) {
                                        return Mono.<WorkflowRun>error(StandardErrorCodes.WORKFLOW_RUN_NOT_FINISHED.conflict(runId, origin.getStatus()));
                                    }
                                    Instant now = this.instantFactory.now();
                                    WorkflowRun again = new WorkflowRun();
                                    again.setCreated(now);
                                    again.setUpdated(now);
                                    again.setWorkflowId(workflow.getId());
                                    again.setProjectId(workflow.getProjectId());
                                    again.setInfrastructureId(origin.getInfrastructureId());
                                    again.setDeviceId(origin.getDeviceId());
                                    again.setParameters(origin.getParameters());
                                    again.setDescription(origin.getDescription());
                                    again.setName(StringUtils.defaultIfBlank(origin.getName(), workflow.getName()) + " (rerun)");
                                    Metadata metadata = new Metadata();
                                    if (origin.getMetadata() != null) {
                                        origin.getMetadata().any().forEach((k, v) -> {
                                            if (!"graal.systems/parent-workflow-run".equals(k) && !RERUN_OF.equals(k)) {
                                                metadata.set(k, v);
                                            }
                                        });
                                    }
                                    metadata.set(RERUN_OF, origin.getId());
                                    again.setMetadata(metadata);
                                    return ReactiveSecurityContextHolder.getContext()
                                            .mapNotNull(c -> c.getAuthentication() instanceof InternalAuthentication a ? AbstractRbacService.principalIdOf(a) : null)
                                            .doOnNext(again::setOwner)
                                            .then(checkGraph(workflow))
                                            .then(checkTasks(tenant, workflow.getProjectId(), workflow.getId(), workflow.getTasks()))
                                            .then(Mono.defer(() -> checkRunnable(tenant, workflow, again)))
                                            .then(Mono.defer(() -> createRun(tenant, again, workflow, created -> reuseSucceeded(tenant, workflow, origin, created, now))));
                                })));
    }

    /** La clé de métadonnée d'un run rejoué : l'id du run d'origine. */
    public static final String RERUN_OF = "rerun_of";

    /** Les étapes réussies du run d'origine (dernière tentative) sont reprises, avant que le nouveau run ne démarre. */
    private Mono<Void> reuseSucceeded(Tenant tenant, Workflow workflow, WorkflowRun origin, WorkflowRun created, Instant now) {
        if (this.workflowRunStepRepositoryAdapter == null) {
            return Mono.empty();
        }
        java.util.Set<String> names = new java.util.HashSet<>();
        for (Task task : workflow.getTasks()) {
            names.add(task.getName());
        }
        return this.workflowRunStepRepositoryAdapter.findSteps(origin.getId())
                .filter(step -> tenant.getId().equals(step.tenantId()) && names.contains(step.taskName()))
                .collectMap(graal.systems.system.WorkflowRunStep::taskName, step -> step, java.util.LinkedHashMap::new)
                .flatMapMany(latest -> Flux.fromIterable(latest.values()))
                .filter(step -> graal.systems.system.WorkflowRunStep.SUCCEEDED.equals(step.status()))
                .concatMap(step -> this.workflowRunStepRepositoryAdapter.reserve(new graal.systems.system.WorkflowRunStep(
                        created.getId(), tenant.getId(), step.taskName(), step.attempt(), step.jobId(), step.jobRunId(),
                        graal.systems.system.WorkflowRunStep.SUCCEEDED, null, now, now, step.outputs(), step.progress(), null, null, null, null)))
                .then();
    }

    private Mono<WorkflowRun> createRun(Tenant tenant, WorkflowRun workflowRun, Workflow workflow,
                                        java.util.function.Function<WorkflowRun, Mono<Void>> afterCreate) {
        workflowRun.setStatus("unknown");

        // `s_system.workflow_run.name` est NOT NULL en base et facultatif au contrat : sans nom, la
        // requete tombe sur `Value for parameter name must not be null` et sort en 500 anonyme.
        // Meme correctif que JobManager.createRun.
        if (StringUtils.isBlank(workflowRun.getName())) {
            workflowRun.setName(JobManager.defaultRunName(workflow.getName(),
                    workflowRun.getCreated() == null ? this.instantFactory.now() : workflowRun.getCreated()));
        }

        String infrastructureId = workflowRun.getInfrastructureId();
        String deviceId = workflowRun.getDeviceId();

        Scope scope;
        Mono<? extends WithTargetAndMetadata> withTargetAndMetadata;
        if (StringUtils.isNotBlank(infrastructureId)) {
            scope = Scope.of(CommonActions.INFRASTRUCTURE, infrastructureId, CommonActions.INFRASTRUCTURE_READ);
            withTargetAndMetadata = this.infrastructureRepositoryAdapter.findInfrastructureById(tenant, infrastructureId);
        } else if (StringUtils.isNotBlank(deviceId)) {
            scope = Scope.of(CommonActions.DEVICE, deviceId, CommonActions.DEVICE_READ);
            withTargetAndMetadata = this.deviceRepositoryAdapter.findDeviceById(tenant, deviceId);
        } else {
            // Un 400 qui NOMME le champ, pas un 500 anonyme : meme correctif que
            // JobManager.createRunForJob (ADR 0014 §1).
            return Mono.error(StandardErrorCodes.MISSING_PARAMETER.wrapAsException("infrastructure_id"));
        }

        return this.rbacService.doIfPermission(tenant,
                scope,
                Mono.zip(Mono.just(workflow), Mono.just(workflowRun), withTargetAndMetadata, this.projectRepositoryAdapter.findProjectById(tenant, workflowRun.getProjectId()))
                        .flatMap(t3 -> this.workflowRepositoryAdapter.createRunForWorkflow(tenant, t3.getT1(), t3.getT2())
                                .flatMap(res -> afterCreate.apply(res).thenReturn(res))
                                .flatMap(res -> this.workflowSchedulerAdapter.run(tenant, workflow, res))
                                .flatMap(r -> ReactiveSecurityContextHolder.getContext()
                                        .map(SecurityContext::getAuthentication)
                                        .flatMap(a -> {
                                            InternalAuthentication authentication = (InternalAuthentication) a;
                                            if (AuthenticationType.USER.equals(authentication.getType())) {
                                                if (t3.getT3() instanceof Infrastructure infrastructure) {
                                                    return this.activityRepositoryAdapter.createWorkflowRun(tenant, authentication.getUser(), t3.getT4(), workflow, workflowRun, infrastructure)
                                                            .thenReturn(r);
                                                } else if (t3.getT3() instanceof Device device) {
                                                    return this.activityRepositoryAdapter.createWorkflowRun(tenant, authentication.getUser(), t3.getT4(), workflow, workflowRun, device)
                                                            .thenReturn(r);
                                                }
                                            }
                                            return Mono.just(r);
                                        })
                                        .onErrorResume(e -> Mono.just(r)))));
    }

    @Override
    public Mono<RunStats> getStatsByWorkflowId(Tenant tenant, Workflow workflow) {
        return this.rbacService.doIfAnyPermissions(tenant, List.of(
                        Scope.of(CommonActions.WORKFLOW, workflow.getId(), CommonActions.WORKFLOW_READ),
                        Scope.of(CommonActions.PROJECT, workflow.getProjectId(), CommonActions.WORKFLOW_READ)
                ),
                this.workflowRepositoryAdapter.getStatsByWorkflowId(tenant, workflow.getId())
        );
    }

    @Override
    public Mono<WorkflowRunStep> decideStep(Tenant tenant, String workflowId, String runId, String taskName, Mono<WorkflowStepDecision> body) {
        return this.findWorkflowById(tenant, workflowId)
                .flatMap(workflow -> this.rbacService.doIfAnyPermissions(tenant, List.of(
                                Scope.of(CommonActions.PROJECT, workflow.getProjectId(), CommonActions.RUN_CREATE),
                                Scope.of(CommonActions.WORKFLOW, workflow.getId(), CommonActions.RUN_CREATE)),
                        this.workflowRepositoryAdapter.findRunByWorkflowIdAndRunId(tenant, workflow.getId(), runId)
                                .switchIfEmpty(Mono.error(() -> new NothingWrittenException(StandardErrorCodes.RUN_NOT_FOUND.getError(runId, workflowId))))
                                .flatMap(run -> {
                                    Task task = workflow.getTasks() == null ? null : workflow.getTasks().stream()
                                            .filter(t -> t != null && taskName.equals(t.getName())).findFirst().orElse(null);
                                    if (!(task instanceof ApprovalTask approval) || this.workflowRunStepRepositoryAdapter == null) {
                                        return Mono.<WorkflowRunStep>error(StandardErrorCodes.WORKFLOW_STEP_NOT_WAITING.conflict(taskName, runId));
                                    }
                                    return waitingApproval(run, taskName).flatMap(step -> currentCaller().flatMap(caller -> {
                                        // Une approbation est HUMAINE (G5', 2026-11-12, critère IND-8) : un jeton machine — Application,
                                        // identité de job, agent, device, serveur MCP en mode Application — ne décide JAMAIS, même nommé
                                        // dans approvers. Avant, il décidait s'il y était nommé : un auteur pouvait y écrire l'id d'une
                                        // Application, et un autre produit décidait une validation humaine de graal.
                                        if (caller.machine()) {
                                            return Mono.<WorkflowRunStep>error(graal.systems.core.SharedErrorCodes.UNAUTHORIZED.wrapAsException(
                                                    "decide step " + taskName + " (an approval is decided by a person: a machine token never decides)"));
                                        }
                                        // Les approbateurs FIGÉS au démarrage de l'étape (revue sécurité du 2026-11-03), à défaut ceux du workflow.
                                        List<String> approvers = frozenApprovers(step, approval);
                                        boolean listed = approvers.contains(caller.principal());
                                        if (!approvers.isEmpty() && !listed) {
                                            return Mono.<WorkflowRunStep>error(graal.systems.core.SharedErrorCodes.UNAUTHORIZED.wrapAsException(
                                                    "decide step " + taskName + " (only its approvers can)"));
                                        }
                                        // Quatre yeux : le lanceur du run ne décide pas (figé au démarrage, à défaut lu dans le workflow).
                                        boolean fourEyes = step.state() != null && step.state().get("forbid_self_approval") instanceof Boolean frozen
                                                ? frozen : Boolean.TRUE.equals(approval.getForbidSelfApproval());
                                        if (fourEyes && caller.principal().equals(run.getOwner())) {
                                            return Mono.<WorkflowRunStep>error(graal.systems.core.SharedErrorCodes.UNAUTHORIZED.wrapAsException(
                                                    "decide step " + taskName + " (the launcher of the run cannot approve it)"));
                                        }
                                        return body.switchIfEmpty(Mono.error(() -> StandardErrorCodes.MISSING_PARAMETER.wrapAsException("approved")))
                                                .flatMap(decision -> decide(tenant, run, step, decision, caller.principal()));
                                    }));
                                })));
    }

    private record Caller(String principal, boolean machine) {
    }

    private static Mono<Caller> currentCaller() {
        return ReactiveSecurityContextHolder.getContext()
                .mapNotNull(c -> c.getAuthentication() instanceof InternalAuthentication a
                        ? new Caller(String.valueOf(AbstractRbacService.principalIdOf(a)),
                        a.getType() != null && !graal.systems.core.AuthenticationType.USER.equals(a.getType()))
                        : null)
                .defaultIfEmpty(new Caller("", true));
    }

    @SuppressWarnings("unchecked")
    static List<String> frozenApprovers(WorkflowRunStep step, ApprovalTask approval) {
        if (step.state() != null && step.state().get("approvers") instanceof List<?> frozen) {
            return frozen.stream().map(String::valueOf).toList();
        }
        return approval.getApprovers() == null ? List.of() : approval.getApprovers();
    }

    private Mono<WorkflowRunStep> waitingApproval(WorkflowRun run, String taskName) {
        return this.workflowRunStepRepositoryAdapter.findSteps(run.getId())
                .filter(step -> taskName.equals(step.taskName()))
                .reduce((a, b) -> a.attempt() >= b.attempt() ? a : b)
                .filter(step -> WorkflowRunStep.RUNNING.equals(step.status()) && "running".equals(run.getStatus()))
                .switchIfEmpty(Mono.error(() -> StandardErrorCodes.WORKFLOW_STEP_NOT_WAITING.conflict(taskName, run.getId())));
    }

    private Mono<WorkflowRunStep> decide(Tenant tenant, WorkflowRun run, WorkflowRunStep step, WorkflowStepDecision decision, String principal) {
        if (decision.getApproved() == null) {
            return Mono.error(StandardErrorCodes.MISSING_PARAMETER.wrapAsException("approved"));
        }
        if (decision.getComment() != null && decision.getComment().length() > 4096) {
            return Mono.error(StandardErrorCodes.WORKFLOW_INVALID.wrapAsException("comment of more than 4096 characters"));
        }
        String taskName = step.taskName();
        Instant now = this.instantFactory.now();
        java.util.Map<String, Object> outputs = new java.util.LinkedHashMap<>();
        outputs.put("approved", decision.getApproved());
        outputs.put("decided_by", principal);
        if (decision.getComment() != null) {
            outputs.put("comment", decision.getComment());
        }
        outputs.put("decided_at", now.toString());
        boolean approved = Boolean.TRUE.equals(decision.getApproved());
        String error = approved ? null : "rejected by " + principal + (decision.getComment() == null ? "" : ": " + decision.getComment());
        String status = approved ? WorkflowRunStep.SUCCEEDED : WorkflowRunStep.FAILED;
        return this.workflowRunStepRepositoryAdapter.finish(run.getId(), taskName, step.attempt(), status, error, outputs,
                        approved ? "approved by " + principal : "rejected by " + principal, now)
                .flatMap(won -> won ? Mono.just(step.finished(status, error, outputs, now))
                        : Mono.error(StandardErrorCodes.WORKFLOW_STEP_NOT_WAITING.conflict(taskName, run.getId())));
    }


    @Override
    public Mono<WorkflowValidation> validateWorkflow(Tenant tenant, Project project, Workflow workflow) {
        return this.rbacService.doIfPermission(tenant, Scope.of(CommonActions.PROJECT, project.getId(), CommonActions.PROJECT_READ),
                Mono.defer(() -> {
                    WorkflowValidation validation = new WorkflowValidation();
                    WorkflowDag dag = null;
                    try {
                        WorkflowDag.checkWritable(workflow);
                        dag = WorkflowDag.of(workflow);
                        validation.setLevels(dag.levels());
                    } catch (graal.systems.core.InternalException | IllegalArgumentException e) {
                        validation.getErrors().add(e.getMessage());
                    }
                    if (StringUtils.isBlank(workflow.getName())) {
                        validation.getErrors().add("the workflow has no name");
                    }
                    if (dag == null) {
                        validation.setValid(false);
                        return Mono.just(validation);
                    }
                    return checkTasks(tenant, project.getId(), workflow.getId(), workflow.getTasks())
                            .then(ScheduleTarget.check(this.rbacService, tenant, null, workflow.getSchedule(), StandardErrorCodes.WORKFLOW_INVALID))
                            .then(Mono.fromCallable(() -> validation))
                            .onErrorResume(graal.systems.core.InternalException.class, e -> {
                                validation.getErrors().add(e.getMessage());
                                return Mono.just(validation);
                            })
                            .map(v -> {
                                v.setValid(v.getErrors().isEmpty());
                                return v;
                            });
                }));
    }

    @Override
    public Mono<Void> checkLaunchable(Tenant tenant, String workflowId) {
        return this.workflowRepositoryAdapter.findWorkflowById(tenant, workflowId)
                .flatMap(workflow -> checkTasks(tenant, workflow.getProjectId(), workflow.getId(), workflow.getTasks()));
    }

    /** Les révisions des définitions (ADR 0102 §6), facultatif comme les autres dépôts de l'orchestration. */
    @lombok.Setter
    @Autowired(required = false)
    private graal.systems.system.adapter.WorkflowRevisionRepositoryAdapter workflowRevisionRepositoryAdapter;

    /** Une révision de plus quand la définition a changé ; un échec ne fait jamais échouer l'écriture du workflow. */
    private Mono<Void> recordRevision(Tenant tenant, Workflow workflow) {
        if (this.workflowRevisionRepositoryAdapter == null) {
            return Mono.empty();
        }
        return currentCaller()
                .flatMap(caller -> this.workflowRevisionRepositoryAdapter.record(tenant, workflow, caller.principal(), this.instantFactory.now()))
                .onErrorResume(e -> {
                    log.warn("workflow {} : révision non enregistrée ({})", workflow.getId(), e.toString());
                    return Mono.empty();
                });
    }

    @Override
    public Flux<WorkflowRevision> findRevisions(Tenant tenant, String workflowId) {
        if (this.workflowRevisionRepositoryAdapter == null) {
            return Flux.error(new graal.systems.core.FeatureDisabledException("workflow-revisions"));
        }
        // findWorkflowById lit le workflow SOUS RBAC : même droit que lui, sinon 404.
        return this.findWorkflowById(tenant, workflowId)
                .switchIfEmpty(Mono.error(() -> StandardErrorCodes.WORKFLOW_NOT_FOUND.wrapAsException(workflowId)))
                .flatMapMany(workflow -> this.workflowRevisionRepositoryAdapter.findRevisions(tenant, workflow.getId()));
    }

    @Override
    public Mono<WorkflowRevision> findRevision(Tenant tenant, String workflowId, int revision) {
        if (this.workflowRevisionRepositoryAdapter == null) {
            return Mono.error(new graal.systems.core.FeatureDisabledException("workflow-revisions"));
        }
        return this.findWorkflowById(tenant, workflowId)
                .switchIfEmpty(Mono.error(() -> StandardErrorCodes.WORKFLOW_NOT_FOUND.wrapAsException(workflowId)))
                .flatMap(workflow -> this.workflowRevisionRepositoryAdapter.findRevision(tenant, workflow.getId(), revision))
                .switchIfEmpty(Mono.error(() -> StandardErrorCodes.WORKFLOW_REVISION_NOT_FOUND.wrapAsException(revision, workflowId)));
    }
}
