// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.domain;

import graal.systems.core.InternalAuthentication;
import graal.systems.core.Metadata;
import graal.systems.core.SystemAuthentications;
import graal.systems.core.Tenant;
import graal.systems.core.adapter.TenantSecretStore;
import graal.systems.core.date.InstantFactory;
import graal.systems.security.rbac.AbstractRbacService;
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.RbacService;
import graal.systems.security.rbac.Scope;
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
import java.util.regex.Pattern;

/**
 * Les déclencheurs sur événement (2026-10-10, registre F3.11, ADR 0046).
 *
 * <p><b>Droits.</b> Un déclencheur LANCE des runs : le créer, le modifier, le supprimer ou faire
 * tourner son secret exige le droit de lancer un run de sa cible ({@code /run/create} sur la cible ou
 * sur le projet), comme {@code POST …/runs} et les backfills. Le lire : ce droit, ou la lecture des
 * runs ({@code /run/read}) du projet ou de la cible. Écouter une SOURCE exige de pouvoir la lire
 * ({@code /job/read}, {@code /workflow/read} ou {@code /bucket/read}) : sinon un déclencheur dirait à
 * son auteur quand le job d'un autre finit, ou quels fichiers arrivent dans un bucket qu'il ne lit pas.
 * Le droit est vérifié AVANT la validation du contenu (pas d'oracle). Les runs lancés partent sous
 * l'identité système, propriétaire {@code SystemAuthentications#SUBJECT}, comme le planificateur.
 *
 * <p><b>Un événement, un run.</b> Chaque événement est noté dans {@code run_trigger_event} par
 * {@code insert … on conflict do nothing} avant tout lancement : seule l'appelante qui l'a écrit lance
 * le run — à deux répliques, et pour une livraison de webhook rejouée. Une chaîne de déclencheurs
 * (A finit → B, B finit → A) s'arrête à {@value #MAX_DEPTH} maillons.
 *
 * <p><b>Webhook.</b> {@code POST /api/v1/triggers/{id}/hooks}, public : en-têtes
 * {@code X-Graal-Timestamp} (secondes Unix, ± {@code graal.system.triggers.hook-tolerance}, 5 min) et
 * {@code X-Graal-Signature: sha256=<hex>} = HMAC-SHA256(secret, {@code timestamp + "." + corps}) ;
 * {@code X-Graal-Delivery} facultatif dédoublonne. Toute raison de refus (déclencheur inconnu, coupé,
 * pas un webhook, signature ou horodatage faux) rend la MÊME réponse : 401.
 */
@Slf4j
@Service
public class TriggerManager implements TriggerManagerInputPort {

    public static final int MAX_DEPTH = 10;
    public static final String DEPTH_KEY = "graal.systems/trigger-depth";
    static final Set<String> RUN_STATUSES = Set.of("complete", "failed", "killed");
    static final int MAX_BODY_IN_EVENT = 3000;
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
    private final String issuers;
    /** L'URL publique de graal-api pour les webhooks ({@code graal.system.triggers.public-url}). */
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
                          @Value("${graal.system.triggers.scan-limit:1000}") int scanLimit,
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
        this.scanLimit = scanLimit;
        this.issuers = issuers;
    }

    static String secretKey(String triggerId) {
        return "trigger:" + triggerId + ":secret";
    }

    // ---------------------------------------------------------------- droits

    /**
     * ADR 0102 (revue sécurité du 2026-11-03) : un run lancé par un déclencheur part sous l'identité système ; les étapes
     * du workflow visé doivent donc passer, sous l'appelant qui l'arme, le contrôle d'un lancement manuel
     * ({@code WorkflowManager#checkTasks} : connexions, passerelle LLM, buckets, cibles…). Sans lui, qui n'a que
     * {@code /run/create} ferait tourner par ce détour des étapes qu'il ne peut pas lancer à la main.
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

    /** Le droit de lancer : sur le projet, ou sur la cible si elle est nommée. */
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

    /** La source doit se LIRE par l'appelant ; même refus (400) qu'elle soit absente, ailleurs ou interdite. */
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

    /** Le contenu, normalisé ; une erreur 400 nommée sinon. Ne lit rien en base. */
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

    /** La cible : du projet du déclencheur ; sa cible d'exécution par défaut est celle de son cron. */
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

    /** Pose l'URL publique d'un webhook (rien pour les autres types, ni sans URL configurée). */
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
        // Absent, ou présent sans droit de lecture : la même réponse (404), pas d'oracle.
        return this.triggers.find(tenant, triggerId).filterWhen(t -> canRead(tenant, t)).map(this::withHookUrl);
    }

    @Override
    public Mono<Trigger> updateTrigger(Tenant tenant, Trigger old, Trigger updated) {
        return canManage(tenant, old.getProjectId(), old.getTargetKind(), old.getTargetId(),
                canManage(tenant, old.getProjectId(), updated.getTargetKind(), updated.getTargetId(),
                        stepsLaunchable(tenant, updated.getTargetKind(), updated.getTargetId()).then(Mono.defer(() -> {
                    // L'identité de la ligne ne change pas par un PATCH.
                    updated.setId(old.getId());
                    updated.setProjectId(old.getProjectId());
                    updated.setType(old.getType());
                    updated.setOwner(old.getOwner());
                    updated.setCreated(old.getCreated());
                    updated.setLastFiredAt(old.getLastFiredAt());
                    updated.setSecret(null);
                    updated.setUpdated(this.instantFactory.now());
                    validate(updated);
                    // Changer de bucket ou de préfixe reprend une ligne de base : pas de rafale sur l'existant.
                    boolean sameSource = Objects.equals(old.getSourceId(), updated.getSourceId()) && Objects.equals(old.getPrefix(), updated.getPrefix());
                    updated.setBaselined(old.isBaselined() && sameSource);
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

    // ---------------------------------------------------------------- lancement

    private static String json(Map<String, Object> event) {
        String text = JSON.writeValueAsString(event);
        // Au-delà de la borne, l'événement est remplacé par son type : jamais un JSON coupé.
        return text.length() <= TriggerContext.MAX_EVENT ? text
                : JSON.writeValueAsString(Map.of("type", String.valueOf(event.get("type")), "truncated", true));
    }

    /**
     * Note l'événement puis, si CETTE appelante l'a noté, lance la cible sous l'identité système. Rend
     * l'événement tel qu'il finit (fired, failed), ou tel qu'il était déjà (livraison rejouée).
     */
    Mono<TriggerEvent> fire(String tenantId, Trigger trigger, String eventKey, Map<String, Object> event, int depth) {
        Instant now = this.instantFactory.now();
        TriggerEvent pending = new TriggerEvent(trigger.getId(), eventKey, tenantId, TriggerEvent.PENDING, null, null, now);
        return this.triggers.remember(pending).flatMap(won -> {
            if (!won) {
                // Déjà vu (livraison rejouée, objet déjà connu, seconde réplique) : rien n'est relancé.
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
            String description = "Lancé par le déclencheur « " + trigger.getName() + " » (" + trigger.getType() + ", " + eventKey + ")";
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
                    .switchIfEmpty(Mono.error(() -> new IllegalStateException("tenant or target not found")))
                    .flatMap(runId -> {
                        log.info("déclencheur {} ({}) : run {} lancé pour {}", trigger.getId(), trigger.getType(), runId, eventKey);
                        return this.triggers.markEvent(trigger.getId(), eventKey, TriggerEvent.FIRED, runId, null, this.instantFactory.now())
                                .thenReturn(new TriggerEvent(trigger.getId(), eventKey, tenantId, TriggerEvent.FIRED, runId, null, now));
                    })
                    .onErrorResume(e -> {
                        String detail = StringUtils.abbreviate(String.valueOf(e.getMessage()), 500);
                        log.warn("déclencheur {} : {} sans run : {}", trigger.getId(), eventKey, detail);
                        return this.triggers.markEvent(trigger.getId(), eventKey, TriggerEvent.FAILED, null, detail, this.instantFactory.now())
                                .thenReturn(new TriggerEvent(trigger.getId(), eventKey, tenantId, TriggerEvent.FAILED, null, detail, now));
                    });
        });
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
                    log.warn("déclencheurs de {} {} : {}", sourceKind, sourceId, e.toString());
                    return Mono.empty();
                })
                .then();
    }

    /** Profondeur d'un run dans une chaîne de déclencheurs : 0 s'il n'a pas été lancé par l'un d'eux. */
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

    // ---------------------------------------------------------------- capteur de préfixe

    @Override
    public Flux<TriggerEvent> scanObjects(Instant now) {
        return this.triggers.findEnabled(Trigger.OBJECT_CREATED, 200)
                .concatMap(found -> SystemAuthentications.runAsSystem(scan(found, now).collectList(), found.tenantId(), this.issuers)
                        .flatMapMany(Flux::fromIterable)
                        .onErrorResume(e -> {
                            log.warn("capteur du déclencheur {} : {}", found.trigger().getId(), e.toString());
                            return Flux.empty();
                        }));
    }

    private Flux<TriggerEvent> scan(TriggerRepositoryAdapter.TenantTrigger found, Instant now) {
        Trigger trigger = found.trigger();
        return this.tenants.findTenantById(found.tenantId())
                .flatMap(tenant -> this.buckets.findBucketByBucketId(tenant, trigger.getSourceId()).map(b -> reactor.util.function.Tuples.of(tenant, b)))
                .flatMapMany(t -> this.bucketManager.listObjects(t.getT1(), t.getT2(), trigger.getPrefix(), this.scanLimit)
                        .collectList()
                        .flatMapMany(objects -> {
                            if (!trigger.isBaselined()) {
                                // Premier tour : la ligne de base. Ce qui est là AVANT ne déclenche rien.
                                return Flux.fromIterable(objects)
                                        .concatMap(o -> this.triggers.remember(new TriggerEvent(trigger.getId(), key(o), found.tenantId(),
                                                TriggerEvent.BASELINE, null, null, now)))
                                        .then(this.triggers.markBaselined(found.tenantId(), trigger.getId(), now))
                                        .thenMany(Flux.empty());
                            }
                            return Flux.fromIterable(objects).concatMap(o -> {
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
                                return fire(found.tenantId(), trigger, key(o), event, 1)
                                        // un objet déjà vu (ligne de base ou tour précédent) ne rend rien
                                        .filter(e -> !TriggerEvent.DUPLICATE.equals(e.status()));
                            });
                        }));
    }

    /** La clé d'un objet : son chemin et sa version (ETag) — un objet RÉÉCRIT redéclenche. */
    static String key(StoredObject o) {
        String etag = o.etag() == null ? "" : o.etag().replace("\"", "");
        String key = "object:" + o.key() + "@" + etag;
        return key.length() <= 1200 ? key : "object:sha256:" + HexFormat.of().formatHex(sha256("", key.getBytes(StandardCharsets.UTF_8)));
    }
}
