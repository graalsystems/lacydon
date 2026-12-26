// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.domain;

import graal.systems.core.InternalAuthentication;
import graal.systems.core.InternalException;
import graal.systems.core.Metadata;
import graal.systems.core.SystemAuthentications;
import graal.systems.core.Tenant;
import graal.systems.core.adapter.TenantSecretStore;
import graal.systems.core.date.InstantFactory;
import graal.systems.security.rbac.AbstractRbacService;
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.RbacService;
import graal.systems.security.rbac.Scope;
import graal.systems.system.Bucket;
import graal.systems.system.CronSchedule;
import graal.systems.system.JobRun;
import graal.systems.system.PlannedJob;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.StoredObject;
import graal.systems.system.Trigger;
import graal.systems.system.TriggerContext;
import graal.systems.system.TriggerEvent;
import graal.systems.system.WorkflowRun;
import graal.systems.system.adapter.BucketRepositoryAdapter;
import graal.systems.system.adapter.JobRepositoryAdapter;
import graal.systems.system.adapter.ProjectRepositoryAdapter;
import graal.systems.system.adapter.TenantRegistryAdapter;
import graal.systems.system.adapter.TriggerRepositoryAdapter;
import graal.systems.system.adapter.WorkflowRepositoryAdapter;
import graal.systems.system.port.BucketManagerInputPort;
import graal.systems.system.port.JobManagerInputPort;
import graal.systems.system.port.TriggerManagerInputPort;
import graal.systems.system.port.WorkflowManagerInputPort;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Lazy;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.util.function.Tuple2;
import tools.jackson.databind.json.JsonMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Event triggers (2026-10-10, registry F3.11, ADR 0046).
 *
 * <p><b>Permissions.</b> A trigger LAUNCHES runs: creating, modifying, deleting it or
 * rotating its secret requires the permission to launch a run of its target ({@code /run/create} on the target
 * or
 * on the project), like {@code POST …/runs} and backfills. Reading it: that permission, or reading the
 * runs ({@code /run/read}) of the project or the target. Listening to a SOURCE requires being able to read it
 * ({@code /job/read}, {@code /workflow/read} or {@code /bucket/read}): otherwise a trigger would tell
 * its author when someone else's job ends, or which files arrive in a bucket they do not read.
 * The permission is checked BEFORE the content is validated (no oracle). Launched runs go under
 * the system identity, owner {@code SystemAuthentications#SUBJECT}, like the scheduler.
 *
 * <p><b>One event, one run.</b> Each event is recorded in {@code run_trigger_event} with
 * {@code insert … on conflict do nothing} before any launch: only the caller that wrote it launches
 * the run — with two replicas, and for a replayed webhook delivery. A chain of triggers
 * (A ends → B, B ends → A) stops at {@value #MAX_DEPTH} links.
 *
 * <p><b>Files.</b> Each round reads the bucket as the API does (a managed bucket takes its endpoint from its
 * infrastructure), every page of the listing up to {@code graal.system.triggers.scan-limit}, and asks the database
 * once per {@value #KEY_BATCH} keys which ones are new. A round that fails, or that stops at the limit, is one row
 * of the trigger's events ({@value TriggerEvent#SENSOR_PREFIX}…), removed by the next round that succeeds.
 * {@value #SIDE_BY_SIDE} triggers are read side by side, and the storage has
 * {@code graal.system.triggers.list-timeout} to answer for each. A round starts {@value #LAUNCHES} runs at
 * most for one trigger, and stops as soon as its owner suspends, edits or deletes it.
 *
 * <p><b>Webhook.</b> {@code POST /api/v1/triggers/{id}/hooks}, public: headers
 * {@code X-Graal-Timestamp} (Unix seconds, ± {@code graal.system.triggers.hook-tolerance}, 5 min) and
 * {@code X-Graal-Signature: sha256=<hex>} = HMAC-SHA256(secret, {@code timestamp + "." + body});
 * an optional {@code X-Graal-Delivery} deduplicates. Every reason for refusal (unknown or disabled trigger,
 * not a webhook, wrong signature or timestamp) returns the SAME response: 401.
 */
@Slf4j
@Service
public class TriggerManager implements TriggerManagerInputPort {

    public static final int MAX_DEPTH = 10;
    public static final String DEPTH_KEY = "graal.systems/trigger-depth";
    static final Set<String> RUN_STATUSES = Set.of("complete", "failed", "killed");
    static final int MAX_BODY_IN_EVENT = 3000;
    /** Triggers read per page by the sensor: every active one is read, whatever their number. */
    static final int TRIGGER_PAGE = 200;
    /** Object keys looked up (or written) per statement. */
    static final int KEY_BATCH = 1000;
    /** The names a baseline covered before the sensor followed the pages of a listing: at most one page. */
    static final int FIRST_PAGE = 1000;
    /** Triggers whose bucket is read at the same time: a slow storage holds one of them, not the round. */
    static final int SIDE_BY_SIDE = 4;
    /** Runs one round starts for one trigger, the rest at the next rounds: every trigger waits for the end of a round. */
    static final int LAUNCHES = 1000;
    private static final String SCAN_LIMIT_EVENT = TriggerEvent.SENSOR_PREFIX + "scan-limit";
    private static final Pattern DELIVERY = Pattern.compile("[A-Za-z0-9._:-]{1,128}");
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final SecureRandom RANDOM = new SecureRandom();

    private final TriggerRepositoryAdapter triggers;
    private final ProjectRepositoryAdapter projects;
    private final JobRepositoryAdapter jobs;
    private final WorkflowRepositoryAdapter workflows;
    private final BucketRepositoryAdapter buckets;
    private final TenantRegistryAdapter tenants;
    private final JobManagerInputPort jobManager;
    private final WorkflowManagerInputPort workflowManager;
    private final BucketManagerInputPort bucketManager;
    private final RbacService rbacService;
    private final TenantSecretStore secretStore;
    private final InstantFactory instantFactory;
    private final Duration hookTolerance;
    private final int scanLimit;
    @lombok.Setter(lombok.AccessLevel.PACKAGE)
    private int launchesPerRound = LAUNCHES;
    private final String issuers;
    /** The public URL of graal-api for webhooks ({@code graal.system.triggers.public-url}). */
    @lombok.Setter
    @Value("${graal.system.triggers.public-url:}")
    private String publicUrl;

    @Autowired
    public TriggerManager(TriggerRepositoryAdapter triggers, ProjectRepositoryAdapter projects, JobRepositoryAdapter jobs,
                          WorkflowRepositoryAdapter workflows, BucketRepositoryAdapter buckets, TenantRegistryAdapter tenants,
                          @Lazy JobManagerInputPort jobManager, @Lazy WorkflowManagerInputPort workflowManager,
                          @Lazy BucketManagerInputPort bucketManager, RbacService rbacService, TenantSecretStore secretStore,
                          InstantFactory instantFactory,
                          @Value("${graal.system.triggers.hook-tolerance:PT5M}") Duration hookTolerance,
                          @Value("${graal.system.triggers.scan-limit:100000}") int scanLimit,
                          @Value("${keycloak.issuers:}") String issuers) {
        this.triggers = triggers;
        this.projects = projects;
        this.jobs = jobs;
        this.workflows = workflows;
        this.buckets = buckets;
        this.tenants = tenants;
        this.jobManager = jobManager;
        this.workflowManager = workflowManager;
        this.bucketManager = bucketManager;
        this.rbacService = rbacService;
        this.secretStore = secretStore;
        this.instantFactory = instantFactory;
        this.hookTolerance = hookTolerance;
        this.scanLimit = Math.max(1, Math.min(scanLimit, Integer.MAX_VALUE - 1));
        this.issuers = issuers;
    }

    public static String secretKey(String triggerId) {
        return "trigger:" + triggerId + ":secret";
    }

    // ---------------------------------------------------------------- rights

    /**
     * ADR 0102 (security review of 2026-11-03): a run launched by a trigger goes under the system identity; the
     * steps
     * of the targeted workflow must therefore pass, under the caller who arms it, the check of a manual launch
     * ({@code WorkflowManager#checkTasks}: connections, LLM gateway, buckets, targets…). Without it, whoever has
     * only
     * {@code /run/create} would run through this detour steps they cannot launch by hand.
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

    private static String targetType(String kind) {
        return PlannedJob.WORKFLOW.equals(kind) ? CommonActions.WORKFLOW : CommonActions.JOB;
    }

    /** The permission to launch: on the project, or on the target if it is named. */
    private <T> Mono<T> canManage(Tenant tenant, String projectId, String targetKind, String targetId, Mono<T> work) {
        List<Scope> scopes = new java.util.ArrayList<>();
        scopes.add(Scope.of(CommonActions.PROJECT, projectId, CommonActions.RUN_CREATE));
        if (StringUtils.isNotBlank(targetId) && (PlannedJob.JOB.equals(targetKind) || PlannedJob.WORKFLOW.equals(targetKind))) {
            scopes.add(Scope.of(targetType(targetKind), targetId, CommonActions.RUN_CREATE));
        }
        return this.rbacService.doIfAnyPermissions(tenant, scopes, work);
    }

    private Mono<Boolean> canRead(Tenant tenant, Trigger trigger) {
        String type = targetType(trigger.getTargetKind());
        return this.rbacService.hasAnyPermissions(tenant, List.of(
                Scope.of(CommonActions.PROJECT, trigger.getProjectId(), CommonActions.RUN_CREATE),
                Scope.of(CommonActions.PROJECT, trigger.getProjectId(), CommonActions.RUN_READ),
                Scope.of(type, trigger.getTargetId(), CommonActions.RUN_CREATE),
                Scope.of(type, trigger.getTargetId(), CommonActions.RUN_READ)));
    }

    /** The source must be READ by the caller; same refusal (400) whether it is absent, elsewhere or forbidden. */
    private Mono<Void> checkSource(Tenant tenant, Trigger trigger) {
        if (Trigger.WEBHOOK.equals(trigger.getType())) {
            return Mono.empty();
        }
        Mono<List<Scope>> scopes;
        if (Trigger.OBJECT_CREATED.equals(trigger.getType())) {
            scopes = this.buckets.findBucketByBucketId(tenant, trigger.getSourceId())
                    .map(b -> List.of(Scope.of(CommonActions.BUCKET, b.getId(), CommonActions.BUCKET_READ)));
        } else if (PlannedJob.WORKFLOW.equals(trigger.getSourceKind())) {
            scopes = this.workflows.findWorkflowById(tenant, trigger.getSourceId())
                    .map(w -> List.of(Scope.of(CommonActions.WORKFLOW, w.getId(), CommonActions.WORKFLOW_READ),
                            Scope.of(CommonActions.PROJECT, w.getProjectId(), CommonActions.WORKFLOW_READ)));
        } else {
            scopes = this.jobs.findJobByJobId(tenant, trigger.getSourceId())
                    .map(j -> List.of(Scope.of(CommonActions.JOB, j.getId(), CommonActions.JOB_READ),
                            Scope.of(CommonActions.PROJECT, j.getProjectId(), CommonActions.JOB_READ)));
        }
        return scopes
                .filterWhen(list -> this.rbacService.hasAnyPermissions(tenant, list))
                .switchIfEmpty(Mono.error(() -> StandardErrorCodes.TRIGGER_INVALID.wrapAsException(
                        "source " + trigger.getSourceId() + " is not a " + trigger.getSourceKind() + " the caller can read")))
                .then();
    }

    // ---------------------------------------------------------------- validation

    /** The content, normalized; an explicit 400 error otherwise. Reads nothing from the database. */
    static void validate(Trigger t) {
        if (StringUtils.isBlank(t.getName()) || t.getName().length() > 255) {
            throw StandardErrorCodes.TRIGGER_INVALID.wrapAsException("name is mandatory (at most 255 characters)");
        }
        if (t.getType() == null || !Trigger.TYPES.contains(t.getType())) {
            throw StandardErrorCodes.TRIGGER_INVALID.wrapAsException("type must be one of " + String.join(", ", Trigger.TYPES));
        }
        if (!PlannedJob.JOB.equals(t.getTargetKind()) && !PlannedJob.WORKFLOW.equals(t.getTargetKind())) {
            throw StandardErrorCodes.TRIGGER_INVALID.wrapAsException("target_kind must be job or workflow");
        }
        if (StringUtils.isBlank(t.getTargetId())) {
            throw StandardErrorCodes.TRIGGER_INVALID.wrapAsException("target_id is mandatory");
        }
        switch (t.getType()) {
            case Trigger.RUN_COMPLETED -> {
                if (!PlannedJob.JOB.equals(t.getSourceKind()) && !PlannedJob.WORKFLOW.equals(t.getSourceKind())) {
                    throw StandardErrorCodes.TRIGGER_INVALID.wrapAsException("source_kind must be job or workflow");
                }
                if (StringUtils.isBlank(t.getSourceId())) {
                    throw StandardErrorCodes.TRIGGER_INVALID.wrapAsException("source_id is mandatory");
                }
                if (t.getSourceKind().equals(t.getTargetKind()) && t.getSourceId().equals(t.getTargetId())) {
                    throw StandardErrorCodes.TRIGGER_INVALID.wrapAsException("a run can not trigger its own target");
                }
                List<String> statuses = t.getStatuses() == null || t.getStatuses().isEmpty() ? List.of("complete") : t.getStatuses();
                if (!RUN_STATUSES.containsAll(statuses)) {
                    throw StandardErrorCodes.TRIGGER_INVALID.wrapAsException("statuses must be among complete, failed, killed");
                }
                t.setStatuses(List.copyOf(new java.util.LinkedHashSet<>(statuses)));
                t.setPrefix(null);
            }
            case Trigger.OBJECT_CREATED -> {
                t.setSourceKind(Trigger.BUCKET);
                if (StringUtils.isBlank(t.getSourceId())) {
                    throw StandardErrorCodes.TRIGGER_INVALID.wrapAsException("source_id (the bucket) is mandatory");
                }
                String prefix = t.getPrefix() == null ? "" : t.getPrefix();
                if (prefix.length() > 1024 || prefix.contains("..") || prefix.chars().anyMatch(c -> c < 0x20)) {
                    throw StandardErrorCodes.TRIGGER_INVALID.wrapAsException("prefix: at most 1024 characters, no '..' nor control character");
                }
                t.setPrefix(prefix);
                t.setStatuses(null);
            }
            default -> {
                t.setSourceKind(null);
                t.setSourceId(null);
                t.setStatuses(null);
                t.setPrefix(null);
            }
        }
    }

    /** The target: of the trigger's project; its default execution target is that of its cron. */
    private Mono<Trigger> checkTarget(Tenant tenant, Trigger t) {
        Mono<String[]> target = PlannedJob.WORKFLOW.equals(t.getTargetKind())
                ? this.workflows.findWorkflowById(tenant, t.getTargetId()).map(w -> new String[]{w.getProjectId(), cronInfrastructure(w.getSchedule())})
                : this.jobs.findJobByJobId(tenant, t.getTargetId()).map(j -> new String[]{j.getProjectId(), cronInfrastructure(j.getSchedule())});
        return target
                .filter(found -> Objects.equals(found[0], t.getProjectId()))
                .switchIfEmpty(Mono.error(() -> StandardErrorCodes.TRIGGER_INVALID.wrapAsException(
                        "target " + t.getTargetId() + " is not a " + t.getTargetKind() + " of this project")))
                .flatMap(found -> {
                    if (StringUtils.isBlank(t.getInfrastructureId()) && StringUtils.isBlank(t.getDeviceId())) {
                        t.setInfrastructureId(found[1]);
                    }
                    if (StringUtils.isBlank(t.getInfrastructureId()) && StringUtils.isBlank(t.getDeviceId())) {
                        return Mono.error(StandardErrorCodes.MISSING_PARAMETER.wrapAsException("infrastructure_id"));
                    }
                    return Mono.just(t);
                });
    }

    private static String cronInfrastructure(graal.systems.system.Schedule schedule) {
        return schedule instanceof CronSchedule cron ? cron.getInfrastructureId() : null;
    }

    private Mono<String> caller() {
        return ReactiveSecurityContextHolder.getContext()
                .map(SecurityContext::getAuthentication)
                .mapNotNull(a -> a instanceof InternalAuthentication ia ? AbstractRbacService.principalIdOf(ia) : null)
                .defaultIfEmpty("");
    }

    static String newSecret() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    // ---------------------------------------------------------------- CRUD

    /** Sets the public URL of a webhook (nothing for the other types, nor without a configured URL). */
    Trigger withHookUrl(Trigger t) {
        if (t != null && Trigger.WEBHOOK.equals(t.getType()) && StringUtils.isNotBlank(this.publicUrl)) {
            t.setHookUrl(StringUtils.removeEnd(this.publicUrl.trim(), "/") + "/api/v1/triggers/" + t.getId() + "/hooks");
        }
        return t;
    }

    @Override
    public Mono<Trigger> createTrigger(Tenant tenant, String projectId, Trigger request) {
        return this.projects.findProjectById(tenant, projectId)
                .switchIfEmpty(Mono.error(() -> StandardErrorCodes.PROJECT_NOT_FOUND.wrapAsException(projectId)))
                .flatMap(project -> canManage(tenant, project.getId(), request.getTargetKind(), request.getTargetId(),
                        stepsLaunchable(tenant, request.getTargetKind(), request.getTargetId()).then(Mono.defer(() -> {
                    Instant now = this.instantFactory.now();
                    Trigger t = new Trigger();
                    t.setId(UUID.randomUUID().toString());
                    t.setProjectId(project.getId());
                    t.setName(request.getName());
                    t.setDescription(request.getDescription());
                    t.setEnabled(request.getEnabled() == null ? Boolean.TRUE : request.getEnabled());
                    t.setType(request.getType());
                    t.setTargetKind(request.getTargetKind());
                    t.setTargetId(request.getTargetId());
                    t.setInfrastructureId(request.getInfrastructureId());
                    t.setDeviceId(request.getDeviceId());
                    t.setSourceKind(request.getSourceKind());
                    t.setSourceId(request.getSourceId());
                    t.setStatuses(request.getStatuses());
                    t.setPrefix(request.getPrefix());
                    t.setCreated(now);
                    t.setUpdated(now);
                    validate(t);
                    String secret = Trigger.WEBHOOK.equals(t.getType()) ? newSecret() : null;
                    return checkTarget(tenant, t)
                            .flatMap(checked -> checkSource(tenant, checked).thenReturn(checked))
                            .flatMap(checked -> caller().flatMap(owner -> {
                                checked.setOwner(owner.isEmpty() ? null : owner);
                                String sealed = secret == null ? null : this.secretStore.seal(tenant, secretKey(checked.getId()), secret);
                                return this.triggers.create(tenant, checked, sealed);
                            }))
                            .doOnNext(created -> created.setSecret(secret))
                            .map(this::withHookUrl);
                }))));
    }

    @Override
    public Flux<Trigger> findTriggers(Tenant tenant, String projectId) {
        return this.triggers.findByProject(tenant, projectId).filterWhen(t -> canRead(tenant, t)).map(this::withHookUrl);
    }

    @Override
    public Mono<Trigger> findTrigger(Tenant tenant, String triggerId) {
        // Absent, or present without the read permission: the same response (404), no oracle.
        return this.triggers.find(tenant, triggerId).filterWhen(t -> canRead(tenant, t)).map(this::withHookUrl);
    }

    @Override
    public Mono<Trigger> updateTrigger(Tenant tenant, Trigger old, Trigger updated) {
        return canManage(tenant, old.getProjectId(), old.getTargetKind(), old.getTargetId(),
                canManage(tenant, old.getProjectId(), updated.getTargetKind(), updated.getTargetId(),
                        stepsLaunchable(tenant, updated.getTargetKind(), updated.getTargetId()).then(Mono.defer(() -> {
                    // The identity of the row does not change through a PATCH.
                    updated.setId(old.getId());
                    updated.setProjectId(old.getProjectId());
                    updated.setType(old.getType());
                    updated.setOwner(old.getOwner());
                    updated.setCreated(old.getCreated());
                    updated.setLastFiredAt(old.getLastFiredAt());
                    updated.setSecret(null);
                    updated.setUpdated(this.instantFactory.now());
                    validate(updated);
                    return checkTarget(tenant, updated)
                            .flatMap(t -> checkSource(tenant, t).thenReturn(t))
                            .flatMap(t -> this.triggers.update(tenant, t))
                            .map(this::withHookUrl);
                }))));
    }

    @Override
    public Mono<Trigger> deleteTrigger(Tenant tenant, String triggerId) {
        return this.triggers.find(tenant, triggerId)
                .switchIfEmpty(Mono.error(() -> StandardErrorCodes.TRIGGER_NOT_FOUND.wrapAsException(triggerId)))
                .flatMap(t -> canManage(tenant, t.getProjectId(), t.getTargetKind(), t.getTargetId(),
                        this.triggers.delete(tenant, t.getId())
                                .then(Mono.fromRunnable(() -> this.secretStore.forget(tenant, secretKey(t.getId()))))
                                .thenReturn(t)));
    }

    @Override
    public Mono<Trigger> rotateSecret(Tenant tenant, String triggerId) {
        return this.triggers.find(tenant, triggerId)
                .switchIfEmpty(Mono.error(() -> StandardErrorCodes.TRIGGER_NOT_FOUND.wrapAsException(triggerId)))
                .flatMap(t -> canManage(tenant, t.getProjectId(), t.getTargetKind(), t.getTargetId(), Mono.defer(() -> {
                    if (!Trigger.WEBHOOK.equals(t.getType())) {
                        return Mono.error(StandardErrorCodes.TRIGGER_INVALID.wrapAsException("only a webhook trigger has a secret"));
                    }
                    String secret = newSecret();
                    return this.triggers.updateSecret(tenant, t.getId(), this.secretStore.seal(tenant, secretKey(t.getId()), secret), this.instantFactory.now())
                            .then(this.triggers.find(tenant, t.getId()))
                            .doOnNext(found -> found.setSecret(secret))
                            .map(this::withHookUrl);
                })));
    }

    @Override
    public Flux<TriggerEvent> findEvents(Tenant tenant, String triggerId) {
        return findTrigger(tenant, triggerId)
                .switchIfEmpty(Mono.error(() -> StandardErrorCodes.TRIGGER_NOT_FOUND.wrapAsException(triggerId)))
                .flatMapMany(t -> this.triggers.events(tenant.getId(), t.getId(), 100));
    }

    // ---------------------------------------------------------------- launch

    private static String json(Map<String, Object> event) {
        String text = JSON.writeValueAsString(event);
        // Beyond the bound, the event is replaced by its type: never a truncated JSON.
        return text.length() <= TriggerContext.MAX_EVENT ? text
                : JSON.writeValueAsString(Map.of("type", String.valueOf(event.get("type")), "truncated", true));
    }

    /**
     * Records the event then, if THIS caller recorded it, launches the target under the system identity. Returns
     * the event as it ends (fired, failed), or as it already was (replayed delivery).
     */
    Mono<TriggerEvent> fire(String tenantId, Trigger trigger, String eventKey, Map<String, Object> event, int depth) {
        Instant now = this.instantFactory.now();
        TriggerEvent pending = new TriggerEvent(trigger.getId(), eventKey, tenantId, TriggerEvent.PENDING, null, null, now);
        return this.triggers.remember(pending).flatMap(won -> {
            if (!won) {
                // Already seen (replayed delivery, object already known, second replica): nothing is relaunched.
                return Mono.just(new TriggerEvent(trigger.getId(), eventKey, tenantId, TriggerEvent.DUPLICATE, null, null, now));
            }
            if (depth > MAX_DEPTH) {
                String detail = "chain of triggers deeper than " + MAX_DEPTH;
                return this.triggers.markEvent(trigger.getId(), eventKey, TriggerEvent.FAILED, null, detail, now)
                        .thenReturn(new TriggerEvent(trigger.getId(), eventKey, tenantId, TriggerEvent.FAILED, null, detail, now));
            }
            Metadata metadata = new Metadata();
            metadata.set(TriggerContext.TRIGGER_KEY, trigger.getId());
            metadata.set(TriggerContext.EVENT_KEY, json(event));
            metadata.set(DEPTH_KEY, String.valueOf(depth));
            String name = "trigger-" + trigger.getName().replaceAll("[^A-Za-z0-9_-]", "-");
            String description = "Launched by trigger '" + trigger.getName() + "' (" + trigger.getType() + ", " + eventKey + ")";
            Mono<String> created = this.tenants.findTenantById(tenantId).flatMap(tenant -> {
                if (PlannedJob.WORKFLOW.equals(trigger.getTargetKind())) {
                    WorkflowRun run = new WorkflowRun();
                    run.setName(name);
                    run.setDescription(description);
                    run.setInfrastructureId(trigger.getInfrastructureId());
                    run.setDeviceId(trigger.getDeviceId());
                    run.setOwner(SystemAuthentications.SUBJECT);
                    run.setMetadata(metadata);
                    return this.workflowManager.createRunForWorkflow(tenant, trigger.getTargetId(), run).map(WorkflowRun::getId);
                }
                JobRun run = new JobRun();
                run.setName(name);
                run.setDescription(description);
                run.setInfrastructureId(trigger.getInfrastructureId());
                run.setDeviceId(trigger.getDeviceId());
                run.setOwner(SystemAuthentications.SUBJECT);
                run.setMetadata(metadata);
                return this.jobManager.createRunForJob(tenant, trigger.getTargetId(), run).map(JobRun::getId);
            });
            return SystemAuthentications.runAsSystem(created, tenantId, this.issuers)
                    .switchIfEmpty(Mono.error(() -> StandardErrorCodes.TRIGGER_INVALID.wrapAsException("tenant or target not found")))
                    .flatMap(runId -> {
                        log.info("trigger {} ({}): run {} launched for {}", trigger.getId(), trigger.getType(), runId, eventKey);
                        return this.triggers.markEvent(trigger.getId(), eventKey, TriggerEvent.FIRED, runId, null, this.instantFactory.now())
                                .thenReturn(new TriggerEvent(trigger.getId(), eventKey, tenantId, TriggerEvent.FIRED, runId, null, now));
                    })
                    .onErrorResume(e -> {
                        String detail = launchFailure(e);
                        log.warn("trigger {}: {} without a run", trigger.getId(), eventKey, e);
                        return this.triggers.markEvent(trigger.getId(), eventKey, TriggerEvent.FAILED, null, detail, this.instantFactory.now())
                                .thenReturn(new TriggerEvent(trigger.getId(), eventKey, tenantId, TriggerEvent.FAILED, null, detail, now));
                    });
        });
    }

    /**
     * What the owner of the trigger reads of a failed launch: the message of an error the API wrote. Any other one may
     * carry an internal address or a piece of SQL: it stays in the log, under the trigger and the event.
     */
    private static String launchFailure(Throwable error) {
        if (error instanceof InternalException || error instanceof graal.systems.core.FeatureDisabledException) {
            return StringUtils.abbreviate(error.getMessage(), 500);
        }
        return "The launch failed for a reason internal to the platform";
    }

    @Override
    public Mono<Void> onRunFinished(Tenant tenant, String sourceKind, String sourceId, String runId, String status, int depth) {
        if (sourceId == null || runId == null || status == null) {
            return Mono.empty();
        }
        String lower = status.toLowerCase(java.util.Locale.ROOT);
        return this.triggers.findBySource(tenant, Trigger.RUN_COMPLETED, sourceKind, sourceId)
                .filter(t -> (t.getStatuses() == null ? List.of("complete") : t.getStatuses()).contains(lower))
                .concatMap(t -> {
                    Map<String, Object> event = new LinkedHashMap<>();
                    event.put("type", Trigger.RUN_COMPLETED);
                    event.put("source_kind", sourceKind);
                    event.put("source_id", sourceId);
                    event.put("run_id", runId);
                    event.put("status", lower);
                    return fire(tenant.getId(), t, "run:" + runId, event, depth + 1);
                })
                .onErrorResume(e -> {
                    log.warn("triggers of {} {}: {}", sourceKind, sourceId, e.toString());
                    return Mono.empty();
                })
                .then();
    }

    /** Depth of a run in a trigger chain: 0 if it was not launched by one of them. */
    public static int depth(Metadata metadata) {
        if (metadata == null || metadata.any() == null) {
            return 0;
        }
        try {
            return Math.max(0, Integer.parseInt(String.valueOf(metadata.any().getOrDefault(DEPTH_KEY, "0"))));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    // ---------------------------------------------------------------- webhook

    static String sign(String secret, String timestamp, byte[] body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            mac.update(timestamp.getBytes(StandardCharsets.UTF_8));
            mac.update((byte) '.');
            mac.update(body);
            return "sha256=" + HexFormat.of().formatHex(mac.doFinal());
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Mono<TriggerEvent> refused() {
        return Mono.error(StandardErrorCodes.TRIGGER_SIGNATURE_INVALID.wrapAsException());
    }

    @Override
    public Mono<TriggerEvent> hook(String triggerId, String timestamp, String signature, String delivery, byte[] body) {
        Instant now = this.instantFactory.now();
        long seconds;
        try {
            seconds = Long.parseLong(StringUtils.defaultString(timestamp));
        } catch (NumberFormatException e) {
            return refused();
        }
        if (Math.abs(now.getEpochSecond() - seconds) > this.hookTolerance.getSeconds() || StringUtils.isBlank(signature)) {
            return refused();
        }
        return this.triggers.findAnyTenant(triggerId)
                .filter(found -> Trigger.WEBHOOK.equals(found.trigger().getType()) && Boolean.TRUE.equals(found.trigger().getEnabled()))
                .flatMap(found -> this.triggers.sealedSecret(found.tenantId(), triggerId)
                        .flatMap(sealed -> this.tenants.findTenantById(found.tenantId())
                                .map(tenant -> this.secretStore.open(tenant, secretKey(triggerId), sealed)))
                        .filter(secret -> MessageDigest.isEqual(sign(secret, timestamp, body).getBytes(StandardCharsets.UTF_8),
                                signature.trim().getBytes(StandardCharsets.UTF_8)))
                        .flatMap(ok -> {
                            String key = "hook:" + (delivery != null && DELIVERY.matcher(delivery).matches() ? delivery
                                    : HexFormat.of().formatHex(sha256(timestamp, body)));
                            Map<String, Object> event = new LinkedHashMap<>();
                            event.put("type", Trigger.WEBHOOK);
                            event.put("delivery", key.substring("hook:".length()));
                            event.put("timestamp", seconds);
                            String text = new String(body, StandardCharsets.UTF_8);
                            if (text.length() <= MAX_BODY_IN_EVENT && isJson(text)) {
                                event.put("body", JSON.readTree(text));
                            } else {
                                event.put("body_sha256", HexFormat.of().formatHex(sha256("", body)));
                            }
                            return fire(found.tenantId(), found.trigger(), key, event, 1);
                        }))
                .switchIfEmpty(refused());
    }

    private static boolean isJson(String text) {
        try {
            JSON.readTree(text);
            return !text.isBlank();
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static byte[] sha256(String prefix, byte[] body) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update(prefix.getBytes(StandardCharsets.UTF_8));
            digest.update(body);
            return digest.digest();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    // ---------------------------------------------------------------- prefix sensor

    @Override
    public Flux<TriggerEvent> scanObjects(Instant now) {
        return enabledPage("")
                .expand(page -> page.size() < TRIGGER_PAGE ? Mono.empty() : enabledPage(page.getLast().trigger().getId()))
                .concatMapIterable(page -> page, 1)
                .flatMap(found -> scan(found, now)
                        .contextWrite(ReactiveSecurityContextHolder.withAuthentication(SystemAuthentications.system(found.tenantId(), this.issuers)))
                        .onErrorResume(RoundOver.class, over -> {
                            log.info("sensor of trigger {}: {}", found.trigger().getId(), over.getMessage());
                            return Flux.empty();
                        })
                        .onErrorResume(e -> {
                            log.warn("sensor of trigger {}: {}", found.trigger().getId(), e.toString());
                            SensorFailure failure = SensorFailure.of(e);
                            return report(found, failure.eventKey(), failure.detail())
                                    .onErrorResume(unwritten -> {
                                        log.warn("sensor of trigger {}: failure not recorded: {}", found.trigger().getId(), unwritten.toString());
                                        return Mono.empty();
                                    })
                                    .thenMany(Flux.empty());
                        }), SIDE_BY_SIDE, 1);
    }

    private Mono<List<TriggerRepositoryAdapter.TenantTrigger>> enabledPage(String afterId) {
        return this.triggers.findEnabled(Trigger.OBJECT_CREATED, afterId, TRIGGER_PAGE).collectList();
    }

    private Flux<TriggerEvent> scan(TriggerRepositoryAdapter.TenantTrigger found, Instant now) {
        Trigger trigger = found.trigger();
        return this.tenants.findTenantById(found.tenantId())
                // Through the manager, not the repository: a managed bucket stores neither endpoint nor region.
                .flatMapMany(tenant -> this.bucketManager.findBucketByBucketId(tenant, trigger.getSourceId())
                        .switchIfEmpty(Mono.error(() -> StandardErrorCodes.BUCKET_NOT_FOUND.wrapAsException(trigger.getSourceId())))
                        .flatMapMany(bucket -> read(found, tenant, bucket, now)));
    }

    /**
     * Reads the listing as it arrives, {@value #KEY_BATCH} objects at a time: what a round launched before a failure
     * stays launched, and a baseline is only marked once the whole listing was read.
     */
    private Flux<TriggerEvent> read(TriggerRepositoryAdapter.TenantTrigger found, Tenant tenant, Bucket bucket, Instant now) {
        Trigger trigger = found.trigger();
        AtomicBoolean cut = new AtomicBoolean();
        AtomicInteger launches = new AtomicInteger();
        // Only asked for a baseline that saw one page: see canStart.
        Mono<Instant> baseline = trigger.isBaselined() && !trigger.isBaselinedAll()
                ? this.triggers.lastBaseline(found.tenantId(), trigger.getId()).defaultIfEmpty(trigger.getCreated())
                : Mono.just(Instant.EPOCH);
        Flux<TriggerEvent> launched = baseline.flatMapMany(since -> this.bucketManager
                // One more than the limit: the only way to know the listing was cut.
                .listObjects(tenant, bucket, trigger.getPrefix(), this.scanLimit + 1)
                .index()
                .doOnNext(o -> {
                    if (o.getT1() >= this.scanLimit) {
                        cut.set(true);
                    }
                })
                .filter(o -> o.getT1() < this.scanLimit)
                .buffer(KEY_BATCH)
                .concatMap(batch -> {
                    Map<Boolean, List<StoredObject>> arrived = batch.stream().collect(Collectors.partitioningBy(
                            o -> canStart(trigger, since, o.getT1(), o.getT2()), Collectors.mapping(Tuple2::getT2, Collectors.toList())));
                    List<String> earlier = arrived.get(false).stream().map(TriggerManager::key).toList();
                    Mono<Void> recorded = earlier.isEmpty() ? Mono.empty()
                            : this.triggers.rememberAll(found.tenantId(), trigger.getId(), earlier, TriggerEvent.BASELINE, now);
                    return fireNew(found, arrived.get(true), launches).concatWith(recorded.then(Mono.empty()));
                }, 0));
        Mono<Void> marked = trigger.isBaselined() && trigger.isBaselinedAll() ? Mono.empty()
                : this.triggers.markBaselined(found.tenantId(), trigger, now);
        // Last, so that the state of the sensor is the most recent row of the events.
        Mono<Void> state = Mono.defer(() -> cut.get()
                ? report(found, SCAN_LIMIT_EVENT, "Only the first " + this.scanLimit + " files under the prefix, in name order, "
                + "are checked: a file that sorts after them starts nothing. Use a narrower prefix or move older files away.")
                : this.triggers.clearSensorFailure(found.tenantId(), trigger.getId()));
        return launched.concatWith(marked.then(Mono.empty())).concatWith(state.then(Mono.empty()));
    }

    /**
     * Whether an object starts a run if no round has seen it; otherwise it is recorded and starts nothing. In a first
     * round, none does. A baseline taken before the sensor followed the pages saw one page of names, folder markers
     * included, and nobody knows where that page ended: a file of the first page starts a run if it was written since.
     */
    private static boolean canStart(Trigger trigger, Instant baseline, long rank, StoredObject o) {
        if (!trigger.isBaselined() || trigger.isBaselinedAll()) {
            return trigger.isBaselined();
        }
        return rank < FIRST_PAGE && (o.lastModified() == null || o.lastModified().isAfter(baseline));
    }

    /** Nothing more starts for this trigger in this round; what is left is for the next one. */
    private static final class RoundOver extends RuntimeException {

        RoundOver(String why) {
            super(why, null, false, false);
        }
    }

    /**
     * Fires for the objects no round has seen. The lookup only spares the writes: {@link #fire} still records each
     * event before launching, so two replicas that both find a key new launch one run.
     */
    private Flux<TriggerEvent> fireNew(TriggerRepositoryAdapter.TenantTrigger found, List<StoredObject> batch, AtomicInteger launches) {
        Trigger trigger = found.trigger();
        if (batch.isEmpty()) {
            return Flux.empty();
        }
        return this.triggers.knownEvents(found.tenantId(), trigger.getId(), batch.stream().map(TriggerManager::key).toList())
                .flatMapMany(known -> Flux.fromIterable(batch)
                        .filter(o -> !known.contains(key(o)))
                        .concatMap(o -> {
                            if (launches.getAndIncrement() >= this.launchesPerRound) {
                                return Mono.error(new RoundOver(this.launchesPerRound + " runs started, the rest at the next round"));
                            }
                            Map<String, Object> event = new LinkedHashMap<>();
                            event.put("type", Trigger.OBJECT_CREATED);
                            event.put("bucket_id", trigger.getSourceId());
                            event.put("key", o.key());
                            if (o.size() != null) {
                                event.put("size", o.size());
                            }
                            if (o.etag() != null) {
                                event.put("etag", o.etag().replace("\"", ""));
                            }
                            return this.triggers.isUnchanged(found.tenantId(), trigger)
                                    .flatMap(same -> same ? fire(found.tenantId(), trigger, key(o), event, 1)
                                            : Mono.error(new RoundOver("suspended, edited or deleted during the round")))
                                    // another replica recorded it in the meantime: it launched the run
                                    .filter(e -> !TriggerEvent.DUPLICATE.equals(e.status()));
                        }));
    }

    private Mono<Void> report(TriggerRepositoryAdapter.TenantTrigger found, String eventKey, String detail) {
        return this.triggers.reportSensorFailure(new TriggerEvent(found.trigger().getId(), eventKey, found.tenantId(),
                TriggerEvent.FAILED, null, detail, this.instantFactory.now()));
    }

    /**
     * Why a round failed, as the owner of the trigger reads it: built from error codes of the platform, never from
     * the message of a client or a driver, which may carry an internal address.
     */
    record SensorFailure(String eventKey, String detail) {

        static SensorFailure of(Throwable error) {
            if (error instanceof graal.systems.core.FeatureDisabledException) {
                return of("unsupported", "The platform can not list this kind of bucket, so this trigger never starts anything.");
            }
            if (!(error instanceof InternalException refusal)) {
                return of("error", "The last check of this trigger failed. It is tried again; if this lasts, ask your operator "
                        + "to read the logs of graal-api.");
            }
            String code = refusal.getError().getCode();
            if (StandardErrorCodes.BUCKET_NOT_FOUND.getCode().equals(code)) {
                return of(code, "The bucket watched by this trigger no longer exists. Choose another bucket, or delete the trigger.");
            }
            if (StandardErrorCodes.BUCKET_STORAGE_REFUSED.getCode().equals(code) || StandardErrorCodes.BUCKET_INVALID.getCode().equals(code)) {
                return of(code, "The files of the bucket can not be listed. " + refusal.getError().getMessage()
                        + ". Check the bucket and its access keys.");
            }
            return of(code, "The files of the bucket can not be listed (" + code + ").");
        }

        private static SensorFailure of(String cause, String detail) {
            return new SensorFailure(TriggerEvent.SENSOR_PREFIX + cause, detail);
        }
    }

    /** The key of an object: its path and version (ETag) — a REWRITTEN object triggers again. */
    static String key(StoredObject o) {
        String etag = o.etag() == null ? "" : o.etag().replace("\"", "");
        String key = "object:" + o.key() + "@" + etag;
        return key.length() <= 1200 ? key : "object:sha256:" + HexFormat.of().formatHex(sha256("", key.getBytes(StandardCharsets.UTF_8)));
    }
}
