// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.domain;

import graal.systems.core.InternalAuthentication;
import graal.systems.core.SystemAuthentications;
import graal.systems.core.Tenant;
import graal.systems.core.date.InstantFactory;
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.RbacService;
import graal.systems.security.rbac.Scope;
import graal.systems.system.Backfill;
import graal.systems.system.BackfillItem;
import graal.systems.system.CronSchedule;
import graal.systems.system.JobRun;
import graal.systems.system.PlannedJob;
import graal.systems.system.Schedule;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.WorkflowRun;
import graal.systems.system.adapter.BackfillRepositoryAdapter;
import graal.systems.system.adapter.JobRepositoryAdapter;
import graal.systems.system.adapter.WorkflowRepositoryAdapter;
import graal.systems.system.port.BackfillManagerInputPort;
import graal.systems.system.port.JobManagerInputPort;
import graal.systems.system.port.WorkflowManagerInputPort;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Lazy;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;

/**
 * Backfills (2026-10-06, `feat/planification-rattrapage`, gap registry F3.12): replaying a
 * cron-scheduled job or workflow on each occurrence of a past interval, each run with its
 * logical date ({@code GRAAL_LOGICAL_DATE}).
 *
 * <p><b>Permissions</b>: creating and canceling = the permission to LAUNCH a run of the target
 * ({@code /run/create} on it or on its project, like {@code POST …/runs}); reading = this permission, or
 * {@code /run/read}, or reading the target. Target absent or of another tenant → 404; no permission → 403.
 *
 * <p><b>Bounds</b>: the target must be scheduled by cron (its occurrences are what is replayed);
 * the interval is in the past ({@code end <= now}); at most {@code graal.system.backfill.max-runs}
 * dates (100 by default); parallelism 1 to {@code graal.system.backfill.max-parallel} (5). A date
 * already held by another backfill of the same target → 400 {@code BACKFILL_OVERLAP}.
 *
 * <p><b>Launching</b>: nothing is launched here — {@code BackfillRunner} reserves the dates little by little
 * and launches each run through the same path as a manual run (enrichers, hence QUOTAS: a quota reached puts
 * the date back to pending, it goes again when the quota frees up). <b>Cancellation</b>: pending dates are
 * canceled, running runs KILLED (same action as a {@code PATCH status=killed}).
 */
@Slf4j
@Service
public class BackfillManager implements BackfillManagerInputPort {

    private final BackfillRepositoryAdapter backfills;
    private final JobRepositoryAdapter jobs;
    private final WorkflowRepositoryAdapter workflows;
    private final JobManagerInputPort jobManager;
    private final WorkflowManagerInputPort workflowManager;
    private final RbacService rbacService;
    private final InstantFactory instantFactory;
    private final int maxRuns;
    private final int maxParallel;
    private final String issuers;

    @Autowired
    public BackfillManager(BackfillRepositoryAdapter backfills, JobRepositoryAdapter jobs, WorkflowRepositoryAdapter workflows,
                           @Lazy JobManagerInputPort jobManager, @Lazy WorkflowManagerInputPort workflowManager,
                           RbacService rbacService, InstantFactory instantFactory,
                           @Value("${graal.system.backfill.max-runs:100}") int maxRuns,
                           @Value("${graal.system.backfill.max-parallel:5}") int maxParallel,
                           @Value("${keycloak.issuers:}") String issuers) {
        this.backfills = backfills;
        this.jobs = jobs;
        this.workflows = workflows;
        this.jobManager = jobManager;
        this.workflowManager = workflowManager;
        this.rbacService = rbacService;
        this.instantFactory = instantFactory;
        this.maxRuns = maxRuns;
        this.maxParallel = maxParallel;
        this.issuers = issuers;
    }

    /** The target as read (without permission check), with its project and schedule. */
    private record Target(String id, String projectId, Schedule schedule) {
    }

    private Mono<Target> target(Tenant tenant, String kind, String targetId) {
        if (PlannedJob.WORKFLOW.equals(kind)) {
            return this.workflows.findWorkflowById(tenant, targetId)
                    .map(w -> new Target(w.getId(), w.getProjectId(), w.getSchedule()))
                    .switchIfEmpty(Mono.error(() -> StandardErrorCodes.WORKFLOW_NOT_FOUND.wrapAsException(targetId)));
        }
        return this.jobs.findJobByJobId(tenant, targetId)
                .map(j -> new Target(j.getId(), j.getProjectId(), j.getSchedule()))
                .switchIfEmpty(Mono.error(() -> StandardErrorCodes.JOB_NOT_FOUND.wrapAsException(targetId)));
    }

    private static String type(String kind) {
        return PlannedJob.WORKFLOW.equals(kind) ? CommonActions.WORKFLOW : CommonActions.JOB;
    }

    /**
     * ADR 0102 (security review of 2026-11-03): a run launched by a backfill starts under the system identity;
     * the steps of the targeted workflow must therefore pass, under the caller who arms it, the check of a
     * manual launch ({@code WorkflowManager#checkTasks}: connections, LLM gateway, buckets, targets…). Without
     * it, someone who only has {@code /run/create} would get steps they cannot launch by hand to run through
     * this detour.
     */
    @lombok.Setter
    @Autowired(required = false)
    @org.springframework.context.annotation.Lazy
    private graal.systems.system.port.WorkflowManagerInputPort workflowManagerInputPort;

    private Mono<Void> stepsLaunchable(Tenant tenant, String kind, String targetId) {
        if (!PlannedJob.WORKFLOW.equals(kind) || StringUtils.isBlank(targetId) || this.workflowManagerInputPort == null) {
            return Mono.empty();
        }
        return this.workflowManagerInputPort.checkLaunchable(tenant, targetId);
    }

    private <T> Mono<T> canLaunch(Tenant tenant, String kind, Target target, Mono<T> work) {
        return this.rbacService.doIfAnyPermissions(tenant, List.of(
                Scope.of(CommonActions.PROJECT, target.projectId(), CommonActions.RUN_CREATE),
                Scope.of(type(kind), target.id(), CommonActions.RUN_CREATE)), work);
    }

    private <T> Mono<T> canRead(Tenant tenant, String kind, Target target, Mono<T> work) {
        String read = PlannedJob.WORKFLOW.equals(kind) ? CommonActions.WORKFLOW_READ : CommonActions.JOB_READ;
        return this.rbacService.doIfAnyPermissions(tenant, List.of(
                Scope.of(CommonActions.PROJECT, target.projectId(), CommonActions.RUN_CREATE),
                Scope.of(type(kind), target.id(), CommonActions.RUN_CREATE),
                Scope.of(CommonActions.PROJECT, target.projectId(), CommonActions.RUN_READ),
                Scope.of(type(kind), target.id(), CommonActions.RUN_READ),
                Scope.of(CommonActions.PROJECT, target.projectId(), read),
                Scope.of(type(kind), target.id(), read)), work);
    }

    /** The logical dates of the backfill, or the 400 error that says why there are none. */
    List<Instant> logicalDates(Schedule schedule, Backfill request, Instant now) {
        if (!(schedule instanceof CronSchedule cron) || cron.getCron() == null) {
            throw StandardErrorCodes.BACKFILL_INVALID.wrapAsException("the target is not scheduled by cron");
        }
        if (request.getStart() == null || request.getEnd() == null) {
            throw StandardErrorCodes.BACKFILL_INVALID.wrapAsException("start and end are mandatory");
        }
        if (!request.getStart().isBefore(request.getEnd())) {
            throw StandardErrorCodes.BACKFILL_INVALID.wrapAsException("start must be before end");
        }
        if (request.getEnd().isAfter(now)) {
            throw StandardErrorCodes.BACKFILL_INVALID.wrapAsException("end must not be in the future");
        }
        int parallel = request.getMaxParallel() == null ? 1 : request.getMaxParallel();
        if (parallel < 1 || parallel > this.maxParallel) {
            throw StandardErrorCodes.BACKFILL_INVALID.wrapAsException("max_parallel must be between 1 and " + this.maxParallel);
        }
        String timezone = (cron.getTimezone() == null ? ZoneId.of("UTC") : cron.getTimezone()).getId();
        List<Instant> dates = JobPlanning.occurrences(cron.getCron().asString(), timezone, request.getStart(), request.getEnd(), this.maxRuns);
        if (dates.isEmpty()) {
            throw StandardErrorCodes.BACKFILL_INVALID.wrapAsException("no occurrence of the cron in this interval");
        }
        if (dates.size() > this.maxRuns) {
            throw StandardErrorCodes.BACKFILL_INVALID.wrapAsException("more than " + this.maxRuns + " runs in this interval");
        }
        return dates;
    }

    @Override
    public Mono<Backfill> createBackfill(Tenant tenant, String kind, String targetId, Backfill request) {
        return target(tenant, kind, targetId)
                .flatMap(target -> canLaunch(tenant, kind, target, stepsLaunchable(tenant, kind, target.id()).then(Mono.defer(() -> {
                    Instant now = this.instantFactory.now();
                    List<Instant> dates = logicalDates(target.schedule(), request, now);
                    CronSchedule cron = (CronSchedule) target.schedule();
                    Backfill backfill = new Backfill();
                    backfill.setId(UUID.randomUUID().toString());
                    backfill.setKind(kind);
                    backfill.setTargetId(target.id());
                    backfill.setStart(request.getStart());
                    backfill.setEnd(request.getEnd());
                    backfill.setMaxParallel(request.getMaxParallel() == null ? 1 : request.getMaxParallel());
                    // The run target: the requested one, otherwise the cron's.
                    boolean asked = StringUtils.isNotBlank(request.getInfrastructureId()) || StringUtils.isNotBlank(request.getDeviceId());
                    backfill.setInfrastructureId(asked ? request.getInfrastructureId() : cron.getInfrastructureId());
                    backfill.setDeviceId(asked ? request.getDeviceId() : cron.getDeviceId());
                    if (StringUtils.isBlank(backfill.getInfrastructureId()) && StringUtils.isBlank(backfill.getDeviceId())) {
                        return Mono.error(StandardErrorCodes.MISSING_PARAMETER.wrapAsException("infrastructure_id"));
                    }
                    backfill.setCreated(now);
                    backfill.setUpdated(now);
                    return author().flatMap(by -> {
                        backfill.setCreatedBy(by.isEmpty() ? null : by);
                        return this.backfills.create(tenant, backfill, dates);
                    });
                }))));
    }

    private Mono<String> author() {
        return ReactiveSecurityContextHolder.getContext()
                .map(SecurityContext::getAuthentication)
                .map(a -> a instanceof InternalAuthentication ia && ia.getUser() != null && ia.getUser().getId() != null
                        ? ia.getUser().getId() : String.valueOf(a.getName()))
                .defaultIfEmpty("");
    }

    @Override
    public Mono<Backfill> findBackfill(Tenant tenant, String kind, String targetId, String backfillId) {
        return target(tenant, kind, targetId)
                .flatMap(target -> canRead(tenant, kind, target, this.backfills.find(tenant, kind, target.id(), backfillId)))
                .switchIfEmpty(Mono.error(() -> StandardErrorCodes.BACKFILL_NOT_FOUND.wrapAsException(backfillId)));
    }

    @Override
    public reactor.core.publisher.Flux<Backfill> findBackfills(Tenant tenant, String kind, String targetId) {
        return target(tenant, kind, targetId)
                .flatMapMany(target -> canRead(tenant, kind, target, this.backfills.list(tenant, kind, target.id(), 100).collectList())
                        .flatMapMany(reactor.core.publisher.Flux::fromIterable));
    }

    @Override
    public Mono<Backfill> cancelBackfill(Tenant tenant, String kind, String targetId, String backfillId) {
        return target(tenant, kind, targetId)
                .flatMap(target -> canLaunch(tenant, kind, target,
                        this.backfills.find(tenant, kind, target.id(), backfillId)
                                .switchIfEmpty(Mono.error(() -> StandardErrorCodes.BACKFILL_NOT_FOUND.wrapAsException(backfillId)))
                                .flatMap(found -> this.backfills.cancel(tenant, kind, target.id(), backfillId, this.instantFactory.now())
                                        .concatMap(item -> kill(tenant, item))
                                        .then(this.backfills.find(tenant, kind, target.id(), backfillId)))));
    }

    /** Kills the run of a launched date, under the system identity; a failure is logged, not propagated. */
    Mono<Void> kill(Tenant tenant, BackfillItem item) {
        if (item.runId() == null) {
            return Mono.empty();
        }
        Mono<?> killed;
        if (PlannedJob.WORKFLOW.equals(item.kind())) {
            killed = this.workflows.findWorkflowById(tenant, item.targetId())
                    .flatMap(w -> this.workflowManager.findRunByWorkflowIdAndRunId(tenant, w.getId(), item.runId())
                            .flatMap(old -> {
                                WorkflowRun next = copy(old);
                                next.setStatus("killed");
                                return this.workflowManager.updateRun(tenant, w, old, next);
                            }));
        } else {
            killed = this.jobs.findJobByJobId(tenant, item.targetId())
                    .flatMap(j -> this.jobManager.findRunByJobIdAndRunId(tenant, j.getId(), item.runId())
                            .flatMap(old -> {
                                JobRun next = copy(old);
                                next.setStatus("killed");
                                return this.jobManager.updateRun(tenant, j, old, next);
                            }));
        }
        return SystemAuthentications.runAsSystem(killed, tenant.getId(), this.issuers)
                .then(this.backfills.markFinished(item, BackfillItem.CANCELLED, "cancelled with its backfill", this.instantFactory.now()))
                .onErrorResume(e -> {
                    log.warn("backfill {}: run {} not killed: {}", item.backfillId(), item.runId(), e.toString());
                    return Mono.empty();
                });
    }

    private static JobRun copy(JobRun old) {
        JobRun next = new JobRun();
        next.setId(old.getId());
        next.setJobId(old.getJobId());
        next.setProjectId(old.getProjectId());
        next.setInfrastructureId(old.getInfrastructureId());
        next.setDeviceId(old.getDeviceId());
        next.setName(old.getName());
        next.setDescription(old.getDescription());
        next.setOwner(old.getOwner());
        next.setContinuous(old.isContinuous());
        next.setCreated(old.getCreated());
        next.setUpdated(old.getUpdated());
        next.setStatus(old.getStatus());
        next.setMetadata(old.getMetadata());
        next.setParameters(old.getParameters());
        return next;
    }

    private static WorkflowRun copy(WorkflowRun old) {
        WorkflowRun next = new WorkflowRun();
        next.setId(old.getId());
        next.setWorkflowId(old.getWorkflowId());
        next.setProjectId(old.getProjectId());
        next.setInfrastructureId(old.getInfrastructureId());
        next.setDeviceId(old.getDeviceId());
        next.setName(old.getName());
        next.setDescription(old.getDescription());
        next.setOwner(old.getOwner());
        next.setCreated(old.getCreated());
        next.setUpdated(old.getUpdated());
        next.setStatus(old.getStatus());
        next.setMetadata(old.getMetadata());
        next.setParameters(old.getParameters());
        return next;
    }
}
