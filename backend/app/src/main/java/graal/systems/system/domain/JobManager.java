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

import graal.systems.core.lowcode.LowCodeLanguages;
import graal.systems.security.rbac.AbstractRbacService;
import graal.systems.system.*;
import graal.systems.system.adapter.*;
import graal.systems.system.port.InstanceTypeManagerInputPort;
import graal.systems.system.port.JobManagerInputPort;
import graal.systems.system.port.ProjectManagerInputPort;
import graal.systems.system.port.QuotaManagerInputPort;
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.CommonRoles;
import graal.systems.security.rbac.RbacService;
import graal.systems.security.rbac.Scope;
import graal.systems.common.SharedPublicUrlsUtils;
import graal.systems.core.*;
import graal.systems.core.date.InstantFactory;
import graal.systems.core.metrics.GraalMeter;
import graal.systems.core.metrics.GraalObservations;
import io.micrometer.common.KeyValues;
import io.micrometer.observation.ObservationRegistry;
import io.micrometer.core.instrument.MeterRegistry;
import graal.systems.network.PublicIpServiceManager;
import graal.systems.network.ServiceProviderIpRange;
import lombok.RequiredArgsConstructor;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Lazy;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.data.util.Pair;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.util.function.Tuple2;
import reactor.util.function.Tuple3;
import reactor.util.function.Tuples;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__({@Autowired, @Lazy}))
public class JobManager implements JobManagerInputPort {

    private final InstantFactory instantFactory;
    private final JobRepositoryAdapter jobRepositoryAdapter;
    private final ProjectRepositoryAdapter projectRepositoryAdapter;
    private final JobSchedulerAdapter jobSchedulerAdapter;
    private final InfrastructureRepositoryAdapter infrastructureRepositoryAdapter;
    private final DeviceRepositoryAdapter deviceRepositoryAdapter;
    private final List<JobEnricher> jobEnrichers;
    private final List<RunEnricher> runEnrichers;
    private final SearchOperationAdapter searchOperationAdapter;
    private final QuotaManagerInputPort quotaManagerInputPort;
    private final RbacService rbacService;

    /**
     * The signing secrets of alert webhooks (2026-10-19); absent in the unit tests that
     * build the manager by hand (the {@code secret} coming from the client is erased anyway).
     */
    @Setter
    @Autowired(required = false)
    @Lazy
    private graal.systems.system.domain.notifications.NotificationSecrets notificationSecrets;

    /** Before the write: webhook ids and secrets; {@code revealed} receives those to return once. */
    private Mono<Void> prepareNotifications(Tenant tenant, String jobId, Notifications previous, Notifications notifications, java.util.Map<String, String> revealed) {
        graal.systems.system.domain.notifications.NotificationSecrets.strip(notifications);
        if (this.notificationSecrets == null) {
            return Mono.empty();
        }
        return this.notificationSecrets.prepare(tenant, graal.systems.system.domain.notifications.NotificationSecrets.JOB, jobId, previous, notifications)
                .doOnNext(revealed::putAll)
                .then();
    }

    /** @see #checkPaymentMethodAndCosts */
    @Setter
    @Value("${graal.billing.payment-method-gate.enabled:false}")
    private boolean paymentMethodGateEnabled;

    /** R0.5: registries an explicit {@code docker_image} may come from ({@link ImageRegistryAllowlist}). */
    @Setter
    @Value("${" + ImageRegistryAllowlist.PROPERTY + ":" + ImageRegistryAllowlist.DEFAULT + "}")
    private String allowedRegistries = ImageRegistryAllowlist.DEFAULT;

    /**
     * Lot L1 (ADR 0083): prefix of the public Harbor project of the runtime images, the only one pulled without
     * credentials or a tenant allowlist ({@link TenantImages}).
     */
    @Setter
    @Value("${" + TenantImages.PUBLIC_PROPERTY + ":" + TenantImages.PUBLIC_DEFAULT + "}")
    private String publicImagePrefix = TenantImages.PUBLIC_DEFAULT;

    /**
     * Is run follow-up ({@code RunEventWatcher}) active? Then a TERMINAL status read on the Kubernetes Job of a run
     * still {@code unknown} is not returned as is ({@link #remoteStatus}).
     */
    @Setter
    @Value("${graal.run.watcher.enabled:true}")
    private boolean runWatcherEnabled = true;

    /** Lot L1 (ADR 0083 §2): Cilium present, so FQDN egress for {@code http} connections is possible (501 otherwise). */
    @Setter
    @Value("${graal.run.network-policy.cilium:false}")
    private boolean ciliumFqdn;

    /**
     * Lot L1: the project connections that a job cites through {@code options.connections}. Per field: constructor
     * frozen by the tests.
     */
    @Setter
    @org.springframework.context.annotation.Lazy
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private graal.systems.system.port.DataConnectionManagerInputPort dataConnections;

    /**
     * Security review of 2026-09-29: a CLIENT token names {@code owner}, and the
     * {@code job-owner} role is set on {@code ("client", owner)}. Without a check, a client designated
     * any other principal as owner — it gave them permissions, or took their
     * name in notifications. {@code owner} must therefore be the caller itself ({@code azp},
     * failing that {@code sub}): absent → 400 {@code MISSING_OWNER}, other → 400 {@code INVALID_OWNER}.
     *
     * @return {@code null} if the owner is the caller, otherwise the error to return
     */
    static <T> Mono<T> checkClientOwner(InternalAuthentication authentication, String owner) {
        if (StringUtils.isBlank(owner)) {
            return Mono.error(StandardErrorCodes.MISSING_OWNER.wrapAsException());
        }
        String caller = AbstractRbacService.principalIdOf(authentication);
        if (caller == null || !caller.equals(owner)) {
            return Mono.error(StandardErrorCodes.INVALID_OWNER.wrapAsException(String.valueOf(caller)));
        }
        return null;
    }

    /** 400 {@code IMAGE_REGISTRY_NOT_ALLOWED} if the job's {@code docker_image} comes from elsewhere. */
    /**
     * Security review of 2026-10-02 (blocking): {@code identity_id} was free at creation and on the
     * PATCH of a job. With {@code /job/edit}, one set on it the identity of ANOTHER application of the
     * tenant (the MCP agent, the identity of another project), and the launch handed the pod whatever
     * THAT identity can read (S3 keys of its buckets, secrets). Setting an identity now requires
     * {@code /identity/use} on it (the "Identity User" role, or {@code /identity/*} of the tenant) —
     * or being that identity. Refusal: 400 {@code IDENTITY_NOT_USABLE}, the same whether the identity exists
     * or not (no oracle).
     */
    Mono<Void> checkIdentityUse(Tenant tenant, String identityId) {
        return IdentityUse.check(this.rbacService, tenant, identityId);
    }

    /**
     * The secrets of a run are pulled by {@code pull-secrets-and-files} UNDER the identity of the job, and this
     * container is only rendered if it exists (optional identity, {@code findOptionalIdentity}). A job
     * with {@code secrets} and no {@code identity_id} therefore ended {@code complete} with its variables EMPTY,
     * without saying anything (measured on dev on 2026-10-28, HashiCorp Vault proof). Explicit refusal, 400.
     */
    /**
     * kafka-mirror (ADR 0105, H10): the job's author reads the source and writes into the target, with THEIR
     * permissions —
     * the run, for its part, reads both streams back under the platform's identity. Without this check, a job would
     * replicate a stream from another project that its author does not read.
     */
    Mono<Void> checkMirrorStreams(Tenant tenant, Job job) {
        if (!(job.getOptions() instanceof KafkaMirrorOptions mirror)) {
            return Mono.empty();
        }
        return this.rbacService.doIfPermission(tenant, CommonActions.STREAM, mirror.getSourceStreamId(), CommonActions.STREAM_READ, Mono.<Void>empty())
                .then(this.rbacService.doIfPermission(tenant, CommonActions.STREAM, mirror.getTargetStreamId(), CommonActions.STREAM_EDIT, Mono.<Void>empty()));
    }

    static Mono<Void> checkSecretsNeedIdentity(Job job) {
        if (job.getSecrets() != null && !job.getSecrets().isEmpty() && StringUtils.isBlank(job.getIdentityId())) {
            return Mono.error(StandardErrorCodes.MISSING_PARAMETER.wrapAsException("identity_id"));
        }
        return Mono.empty();
    }

    /**
     * Lot L1 (ADR 0083): the PER-TENANT image allowlist (400 {@code IMAGE_NOT_ALLOWED_FOR_TENANT}) and the
     * connections cited by the job (400 {@code RUN_CONNECTION_INVALID}, 501 {@code feature_disabled}
     * {@code run-egress/fqdn} without Cilium), in addition to the global allowlist. At launch, the adapter
     * redoes the same checks: the write is not the only door.
     */
    Mono<Void> checkDockerImage(Tenant tenant, Job job) {
        return checkImage(tenant, job).then(checkConnections(tenant, job));
    }

    /** The images only (global and tenant allowlists): no connection read. */
    private Mono<Void> checkImage(Tenant tenant, Job job) {
        return checkDockerImage(job)
                .then(Mono.fromRunnable(() -> TenantImages.check(job, tenant, this.publicImagePrefix)));
    }

    private Mono<Void> checkConnections(Tenant tenant, Job job) {
        // Deferred: a hadoop-assess or hdfs-copy job receives its connections from an earlier step of the chain.
        return Mono.defer(() -> checkConnectionsNow(tenant, job));
    }

    private Mono<Void> checkConnectionsNow(Tenant tenant, Job job) {
        // ADR 0109: a BOUND connection is also cited (it opens the run's network egress).
        List<String> ids = job == null ? null : graal.systems.system.ConnectionBindingRules.connectionIds(job.getOptions());
        if (ids == null || ids.isEmpty()) {
            return Mono.empty();
        }
        if (this.dataConnections == null) {
            return Mono.error(() -> StandardErrorCodes.RUN_CONNECTION_INVALID.wrapAsException("No data connection service: the connections of the job cannot be checked"));
        }
        return this.dataConnections.internalFindConnections(tenant, job.getProjectId()).collectList().handle((all, sink) -> {
            try {
                List<DataConnection> selected = RunConnections.select(ids, all, job.getProjectId());
                RunConnections.requireFqdnSupport(selected, this.ciliumFqdn);
                RunConnections.of(selected);
            } catch (RuntimeException refused) {
                sink.error(refused);
            }
        }).then();
    }

    /**
     * ADR 0109: the connections BOUND to the job ({@code options.connection_bindings}). Shape (at most 16, role,
     * prefix
     * valid, unique, not reserved, not nested), then each connection: from the SAME project as the job (a connection
     * of
     * another project or another tenant does not exist here), READABLE by the caller ({@code /project/read}, the
     * read
     * rule of connections), of a type the run knows how to receive, and none of whose variables is already set by
     * {@code options.env}. Any refusal: 400 {@code JOB_INVALID} naming the binding. Nothing is opened here: the
     * secrets
     * are decided at launch, under the job's IDENTITY.
     *
     * @param stored the job before the change, {@code null} for a new one: the connections it already binds stay
     *               without {@code /project/read}
     */
    Mono<Void> checkConnectionBindings(Tenant tenant, Job stored, Job job) {
        return Mono.defer(() -> {
            List<graal.systems.system.ConnectionBinding> bindings = job == null || job.getOptions() == null ? null
                    : job.getOptions().getConnectionBindings();
            if (bindings == null || bindings.isEmpty()) {
                return Mono.<Void>empty();
            }
            try {
                graal.systems.system.ConnectionBindingRules.validate(bindings);
            } catch (RuntimeException refused) {
                return Mono.error(refused);
            }
            if (this.dataConnections == null) {
                return Mono.error(graal.systems.system.ConnectionBindingRules.invalid(
                        "connection_bindings: the data connection service is not available"));
            }
            Project project = new Project();
            project.setId(job.getProjectId());
            java.util.Map<String, String> userEnv = job.getOptions().getEnv();
            java.util.Set<String> alreadyBound = boundConnections(stored);
            return Flux.range(0, bindings.size())
                    .concatMap(i -> {
                        graal.systems.system.ConnectionBinding b = bindings.get(i);
                        Mono<DataConnection> connection = alreadyBound.contains(b.getConnectionId())
                                ? this.dataConnections.internalFindConnections(tenant, job.getProjectId())
                                .filter(c -> b.getConnectionId().equals(c.getId())).next()
                                : this.dataConnections.findConnectionById(tenant, project, b.getConnectionId());
                        return connection
                                .onErrorMap(e -> e instanceof graal.systems.core.InternalException ie && ie.getError() != null
                                                && "UNAUTHORIZED".equals(ie.getError().getCode()),
                                        e -> graal.systems.system.ConnectionBindingRules.invalid("connection_bindings[" + i + "]: connection "
                                                + b.getConnectionId() + " is not readable by the caller (/project/read on project " + job.getProjectId() + ")"))
                                .switchIfEmpty(Mono.error(() -> graal.systems.system.ConnectionBindingRules.invalid("connection_bindings[" + i
                                        + "]: " + b.getConnectionId() + " is not a data connection of project " + job.getProjectId())))
                                .handle((c, sink) -> {
                                    try {
                                        graal.systems.system.ConnectionBindingRules.check(i, b, c, userEnv);
                                        sink.next(c);
                                    } catch (RuntimeException refused) {
                                        sink.error(refused);
                                    }
                                });
                    })
                    .then();
        });
    }

    private static java.util.Set<String> boundConnections(Job job) {
        if (job == null || job.getOptions() == null || job.getOptions().getConnectionBindings() == null) {
            return java.util.Set.of();
        }
        return job.getOptions().getConnectionBindings().stream().map(graal.systems.system.ConnectionBinding::getConnectionId)
                .filter(Objects::nonNull).collect(Collectors.toSet());
    }

    Mono<Void> checkDockerImage(Job job) {
        // A runtime image build job (ADR 0097) is only created by RuntimeManager, which puts
        // RuntimeBuilds.InternalLaunch in the Reactor context; through POST/PATCH /jobs: 400 JOB_INVALID.
        // (Debt 53, 2026-10-03: it was 501, the kaniko path being disabled.)
        if (job != null && job.getOptions() instanceof RuntimeOptions) {
            return refuseOutsideRuntimeBuilds();
        }
        return Mono.fromRunnable(() -> ImageRegistryAllowlist.checkJob(job, ImageRegistryAllowlist.parse(this.allowedRegistries)));
    }

    /** 501 {@value HadoopOptions#FEATURE} for a raw {@code hadoop} job (type disabled on 2026-11-03), empty otherwise. */
    static Mono<Void> refuseHadoopJobType(Job job) {
        return job != null && job.getOptions() instanceof HadoopOptions
                ? Mono.error(() -> new FeatureDisabledException(HadoopOptions.FEATURE)) : Mono.empty();
    }

    /**
     * The connection test job ({@link graal.systems.system.ConnectionTestRuns}): under
     * {@link graal.systems.system.ConnectionTestRuns.Launch} (set by {@code ConnectionTestRunManager}, no HTTP
     * client can set it), it is REPLACED in memory by its canonical form — the stored job only provides its
     * identity, the only connection cited is that of the test; without this marker, 400 {@code JOB_INVALID}. Another
     * job
     * under this marker is refused likewise. The others pass through as is.
     */
    static Mono<Job> connectionTestLaunch(Job job) {
        return Mono.deferContextual(ctx -> {
            java.util.Optional<graal.systems.system.ConnectionTestRuns.Launch> launch =
                    ctx.getOrEmpty(graal.systems.system.ConnectionTestRuns.Launch.class);
            boolean testJob = graal.systems.system.ConnectionTestRuns.isTestJob(job);
            if (!testJob && launch.isEmpty()) {
                return Mono.just(job);
            }
            if (!testJob || launch.isEmpty() || launch.get().connection() == null || launch.get().connection().getId() == null) {
                return Mono.error(StandardErrorCodes.JOB_INVALID.wrapAsException(graal.systems.system.ConnectionTestRuns.NOT_A_PUBLIC_JOB));
            }
            if (!job.getProjectId().equals(launch.get().connection().getProjectId())) {
                return Mono.error(StandardErrorCodes.JOB_INVALID.wrapAsException(graal.systems.system.ConnectionTestRuns.NOT_A_PUBLIC_JOB));
            }
            // Instance type and deadline: the manager's (settings), never those of the stored job, which a PATCH changes.
            return Mono.just(graal.systems.system.ConnectionTestRuns.canonicalJob(job, launch.get().connection().getId(),
                    launch.get().instanceType(), launch.get().timeoutSeconds()));
        });
    }

    /** Empty under {@link graal.systems.system.RuntimeBuilds.InternalLaunch}, 400 {@code JOB_INVALID} otherwise. */
    static Mono<Void> refuseOutsideRuntimeBuilds() {
        return Mono.deferContextual(ctx -> ctx.hasKey(graal.systems.system.RuntimeBuilds.InternalLaunch.class)
                ? Mono.<Void>empty()
                : Mono.error(StandardErrorCodes.JOB_INVALID.wrapAsException(graal.systems.system.RuntimeBuilds.NOT_A_PUBLIC_JOB)));
    }

    /** Freezes the job's low-code definition in the run metadata (existing contract field). */
    /** The metadata of a run that only {@link #freezeLowCodeDefinition} writes. */
    static final List<String> FROZEN_LOWCODE_KEYS = LowCodeCredentials.RUN_KEYS;

    /**
     * Control review of 2026-09-30, point 3: {@code PATCH /jobs/{job}/runs/{run}} rewrote the
     * run metadata, hence the frozen definition AND its fingerprint, which the init-container has translated.
     * The four {@code lowcode_*} keys are copied over from the stored run: a PATCH neither changes
     * nor removes them, and cannot add any to a run that has none.
     */
    static void keepFrozenLowCodeDefinition(JobRun oldJobRun, JobRun newJobRun) {
        if (newJobRun.getMetadata() == null) {
            newJobRun.setMetadata(new Metadata());
        }
        // ADR 0097: the specification of an image build (runtime_build) is frozen likewise.
        List<String> keys = new java.util.ArrayList<>(FROZEN_LOWCODE_KEYS);
        keys.add(graal.systems.system.RuntimeBuilds.RUN_METADATA);
        // ADR 0071, addendum: the marker and the result of a connection test are neither set nor changed by PATCH.
        keys.add(graal.systems.system.ConnectionTestRuns.RUN_MARKER);
        keys.add(graal.systems.system.ConnectionTestRuns.RUN_RESULT);
        keys.add(graal.systems.system.ConnectionTestRuns.RUN_LOCK);
        // #1048: the explicit reason for a run's failure is written by the server alone.
        keys.add(graal.systems.system.RunFailures.RUN_METADATA);
        for (String key : keys) {
            Object frozen = oldJobRun.getMetadata() == null ? null : oldJobRun.getMetadata().any().get(key);
            if (frozen == null) {
                newJobRun.getMetadata().any().remove(key);
            } else {
                newJobRun.getMetadata().any().put(key, frozen);
            }
        }
    }

    public static void freezeLowCodeDefinition(Job job, JobRun jobRun) {
        if (!(job.getOptions() instanceof LowCodeOptions options) || options.getDefinition() == null) {
            return;
        }
        if (jobRun.getMetadata() == null) {
            jobRun.setMetadata(new Metadata());
        }
        String definition = options.getDefinition().toString();
        jobRun.getMetadata().set(LowCodeCredentials.RUN_DEFINITION, definition);
        jobRun.getMetadata().set(LowCodeCredentials.RUN_DEFINITION_SHA256, LowCodeCredentials.sha256(definition));
        jobRun.getMetadata().set(LowCodeCredentials.RUN_MODE, options.getMode());
        jobRun.getMetadata().set(LowCodeCredentials.RUN_IDENTITY, job.getIdentityId());
    }

    /**
     * 400 {@code LOWCODE_LITERAL_CREDENTIALS} if the low-code definition carries a literal S3 key
     * (fix/lowcode-definition, 2026-09-29): it would be stored in clear text in the job options.
     * Refused at creation, on update and at the launch of a run (jobs written before).
     */
    static Mono<Void> checkLowCodeCredentials(Job job) {
        return Mono.fromRunnable(() -> {
            if (job.getOptions() instanceof LowCodeOptions options) {
                LowCodeLanguages.requireRunnable(options.getMode());
                LowCodeCredentials.check(options.getDefinition(), "job definition");
            }
        });
    }
    private final FirewallRegistryAdapter firewallRegistryAdapter;
    private final InstanceTypeManagerInputPort instanceTypeManagerInputPort;
    private final PublicIpServiceManager publicIpServiceManager;
    private final CostRepositoryAdapter costRepositoryAdapter;
    private final PaymentMethodRepositoryAdapter paymentMethodRepositoryAdapter;
    private final CodeVerifierAdapter codeVerifierAdapter;
    private final ActivityRepositoryAdapter activityRepositoryAdapter;
    private final ProjectManagerInputPort projectManagerInputPort;
    private final SharedPublicUrlsUtils sharedPublicUrlsUtils;
    /** The due times of scheduled jobs, read by the internal scheduler (R2.3, ADR 0018). */
    private final JobScheduleRepositoryAdapter jobScheduleRepositoryAdapter;
    /** Retained run logs and reports: they go with the job or the run (lots L3 and L4). */
    private final graal.systems.system.port.RunRetentionManagerInputPort runRetentionManagerInputPort;

    @Override
    public Mono<JobRun> updateRun(Tenant tenant, Job job, JobRun oldJobRun, JobRun newJobRun) {
        List<Scope> accepted = new java.util.ArrayList<>(List.of(
                Scope.of(CommonActions.JOB, job.getId(), CommonActions.JOB_EDIT),
                Scope.of(CommonActions.PROJECT, job.getProjectId(), CommonActions.JOB_DELETE)));
        // Asked before anything completes or changes the new run.
        if (onlyCancels(oldJobRun, newJobRun)) {
            accepted.add(Scope.of(CommonActions.JOB, job.getId(), CommonActions.RUN_CANCEL));
            accepted.add(Scope.of(CommonActions.PROJECT, job.getProjectId(), CommonActions.RUN_CANCEL));
        }
        return this.rbacService.doIfAnyPermissions(tenant, accepted, checkStatus(oldJobRun.getStatus(), newJobRun.getStatus(), StandardErrorCodes.JOB_INVALID)
                .then(UserLabels.verify(newJobRun.getMetadata(), StandardErrorCodes.JOB_INVALID))
                .then(Mono.defer(() -> internalUpdateRun(tenant, job, oldJobRun, newJobRun))));
    }

    /**
     * The status of a run says what the platform saw of it. A caller sets one alone, "killed", which stops the run: any
     * other word, "cancelled" included, was written as it came while the program went on.
     */
    static Mono<Void> checkStatus(String before, String after, StandardErrorCodes refusal) {
        return java.util.Objects.equals(before, after) || KILLED.equals(after) ? Mono.empty()
                : Mono.error(refusal.wrapAsException("the status of a run follows what the run does. To cancel a run, set its status to \"killed\""));
    }

    private static final tools.jackson.databind.json.JsonMapper RUN_DOCUMENTS =
            tools.jackson.databind.json.JsonMapper.builder().build();

    /**
     * True when {@code after} is the run {@code before}, not yet finished, with its status turned into "killed" and
     * nothing else: all that {@code /run/cancel} allows. The two are compared whole, as the JSON a PATCH works on, so
     * that a field added to a run is compared too.
     */
    static boolean onlyCancels(Object before, Object after) {
        var expected = (tools.jackson.databind.node.ObjectNode) RUN_DOCUMENTS.readTree(RUN_DOCUMENTS.writeValueAsString(before));
        String status = expected.path("status").asString(null);
        if (status == null || graal.systems.system.RunStatuses.isTerminal(status)) {
            return false;
        }
        expected.put("status", KILLED);
        return expected.equals(RUN_DOCUMENTS.readTree(RUN_DOCUMENTS.writeValueAsString(after)));
    }

    static final String KILLED = "killed";
    /** Statuses of a finished run: killing it does not rewrite them (a "complete" run stays so). */
    static final java.util.Set<String> TERMINAL = graal.systems.system.RunStatuses.TERMINAL;

    static String statusAfterKill(String before) {
        return before != null && TERMINAL.contains(before.toLowerCase(java.util.Locale.ROOT)) ? before : KILLED;
    }

    /**
     * Log archive (lazy: it goes through the scheduler, which depends on this manager); absent from the tests that
     * build it by hand.
     */
    private RunLogArchiver runLogArchiver;

    @Autowired(required = false)
    void setRunLogArchiver(@org.springframework.context.annotation.Lazy RunLogArchiver runLogArchiver) {
        this.runLogArchiver = runLogArchiver;
    }

    /** Time left to the log archive of a canceled run: beyond that, the cleanup goes ahead. */
    static final java.time.Duration KILL_ARCHIVE_TIMEOUT = java.time.Duration.ofSeconds(10);

    private Mono<Void> archiveBeforeKill(Tenant tenant, Job job, JobRun run) {
        if (this.runLogArchiver == null) {
            return Mono.empty();
        }
        return this.runLogArchiver.archive(tenant, job, run)
                .timeout(KILL_ARCHIVE_TIMEOUT, Mono.fromRunnable(() -> log.warn("Run {} canceled: log archiving abandoned after {}", run.getId(), KILL_ARCHIVE_TIMEOUT)));
    }

    private Mono<JobRun> internalUpdateRun(Tenant tenant, Job job, JobRun oldJobRun, JobRun newJobRun) {
        keepFrozenLowCodeDefinition(oldJobRun, newJobRun);
        Mono<JobRun> res = Mono.just(newJobRun);
        boolean killing = !oldJobRun.getStatus().equals(newJobRun.getStatus()) && KILLED.equals(newJobRun.getStatus());
        if (killing) {
            // The status only comes from here once the cleanup is done. Before (measured on dev on 2026-10-02):
            // the old status was put back "for the watcher to decide" — but the deleted Job emits
            // no end event anymore, the run stayed "running" forever.
            String before = oldJobRun.getStatus();
            newJobRun.setStatus(before);
            // The log first: the cleanup deletes the pods, and with them everything Kubernetes kept of it.
            // A program that could not be stopped fails the cancel: nothing is written, the run keeps its status.
            Mono<Void> stop = cleanForKilledRun(tenant, job, newJobRun);
            res = archiveBeforeKill(tenant, job, oldJobRun)
                    .then(graal.systems.system.RunStatuses.isTerminal(before) ? withoutStopFailure(newJobRun, stop) : stop)
                    .then(Mono.fromSupplier(() -> {
                        newJobRun.setStatus(statusAfterKill(before));
                        return newJobRun;
                    }));
        }
        res = res.map(r -> {
            r.setUpdated(this.instantFactory.now());
            return r;
        });
        return res.flatMap(r -> this.jobRepositoryAdapter.updateExistingRun(tenant, job, newJobRun))
                // A killed run emits no end event anymore (its Job is deleted): its end is counted here,
                // and only if it was not already finished (statusAfterKill then keeps the old status).
                .doOnNext(saved -> {
                    if (killing && KILLED.equals(newJobRun.getStatus())) {
                        this.runMetrics.finished(RunMetrics.type(job), KILLED,
                                newJobRun.getCreated() != null ? newJobRun.getCreated() : oldJobRun.getCreated(),
                                null, newJobRun.getUpdated());
                    }
                })
                .flatMap(saved -> killing && KILLED.equals(newJobRun.getStatus())
                        ? finishKilledRun(tenant, job, oldJobRun, newJobRun).thenReturn(saved)
                        : Mono.just(saved));
    }

    /** Run usage (billing); absent from the tests that build this manager by hand. */
    private UsageRepositoryAdapter usageRepositoryAdapter;

    @Autowired(required = false)
    void setUsageRepositoryAdapter(UsageRepositoryAdapter usageRepositoryAdapter) {
        this.usageRepositoryAdapter = usageRepositoryAdapter;
    }

    /** ADR 0105, lot H7: the YARN containers reserved by a run, billed on its cancellation too. */
    private graal.systems.system.adapter.YarnContainerRepositoryAdapter yarnContainerRepositoryAdapter;

    @Autowired(required = false)
    void setYarnContainerRepositoryAdapter(graal.systems.system.adapter.YarnContainerRepositoryAdapter adapter) {
        this.yarnContainerRepositoryAdapter = adapter;
    }

    private Mono<List<graal.systems.system.YarnContainer>> yarnContainers(Tenant tenant, String runId) {
        return this.yarnContainerRepositoryAdapter == null ? Mono.just(List.of())
                : this.yarnContainerRepositoryAdapter.findByRuns(tenant, List.of(runId)).collectList();
    }

    /**
     * The end of a CANCELED run (2026-10-26, usage-based billing): it emits no end event anymore (its
     * Job is deleted), so nothing wrote its usage — a run killed after three hours cost
     * nothing. It is marked finished by the SAME conditional write as the events
     * ({@code transitionRun}, {@code finished_at}): only the winner bills, two concurrent stops (PATCH
     * and workflow stop) or an end that arrived in between do not write twice. Billed duration:
     * effective start ({@code started_at}, read from the database BEFORE the stop) → cancellation; never started =
     * 0.
     * A failure is logged: the stop, for its part, did happen.
     */
    private Mono<Void> finishKilledRun(Tenant tenant, Job job, JobRun oldJobRun, JobRun killed) {
        return this.jobRepositoryAdapter.transitionRun(tenant, job, killed, true)
                .flatMap(won -> {
                    if (!Boolean.TRUE.equals(won) || this.usageRepositoryAdapter == null) {
                        return Mono.<Void>empty();
                    }
                    return yarnContainers(tenant, oldJobRun.getId()).flatMap(containers -> {
                    List<Usage> usages = new ArrayList<>(RunUsage.usages(job, oldJobRun, job.getId(), oldJobRun.getId(),
                            oldJobRun.getStartedAt(), killed.getUpdated()));
                    usages.addAll(RunUsage.containerUsages(job, oldJobRun, job.getId(), oldJobRun.getId(), containers,
                            oldJobRun.getStartedAt(), killed.getUpdated()));
                    if (usages.isEmpty()) {
                        log.info("Run {}/{} canceled: no instance usage (start {})", job.getId(), oldJobRun.getId(),
                                oldJobRun.getStartedAt() == null ? "unknown" : oldJobRun.getStartedAt());
                        return Mono.<Void>empty();
                    }
                    return this.usageRepositoryAdapter.createUsages(tenant, usages).then();
                    });
                })
                .onErrorResume(e -> {
                    log.error("Run {}/{} canceled: instance usage not written", job.getId(), oldJobRun.getId(), e);
                    return Mono.empty();
                });
    }

    /**
     * The cleanup of a killed run. On a device in agent mode (ADR 0085), there is no apiserver to
     * reach: a {@code cancel} command (or the desired state without this service) goes to the device;
     * elsewhere, the Kubernetes scheduler deletes its objects.
     */
    private Mono<Void> cleanForKilledRun(Tenant tenant, Job job, JobRun run) {
        return cleanOnTarget(tenant, job, run, Mono.defer(() -> this.jobSchedulerAdapter.cleanForRun(tenant, job, run)));
    }

    /**
     * The cleanup of a run being deleted (the run alone, or its whole job): a run still alive on an
     * agent device — a service especially — is removed from the device; without this, it runs there
     * endlessly (e2e proof of 2026-10-19). A finished run has nothing left there.
     */
    private Mono<Void> cleanForDeletedRun(Tenant tenant, Job job, JobRun run, Mono<Void> otherwise) {
        if (graal.systems.system.RunStatuses.isTerminal(run.getStatus())) {
            return otherwise;
        }
        return cleanOnTarget(tenant, job, run, otherwise);
    }

    /**
     * The cleanup of a run that is over, or whose row goes away: there is no status left to keep true. What its cluster
     * did not delete is logged; for a deleted run, the periodic cleanup, where it is enabled, deletes it later.
     */
    private static Mono<Void> withoutStopFailure(JobRun run, Mono<Void> cleanup) {
        return cleanup.onErrorResume(graal.systems.core.BadGatewayException.class, e -> {
            log.warn("Run {} ({}): objects left where it ran — {}", run.getId(), run.getStatus(), e.getMessage());
            return Mono.empty();
        });
    }

    /** The live runs of a job being deleted, removed from their agent devices; the rest goes through {@code cleanForJob}. */
    private Mono<Void> cleanAgentRunsForJob(Tenant tenant, Job job) {
        if (this.deviceRepositoryAdapter == null) {
            return Mono.empty();
        }
        return this.jobRepositoryAdapter.findRunsByJobId(tenant, job)
                .filter(r -> StringUtils.isNotBlank(r.getDeviceId()))
                .concatMap(r -> cleanForDeletedRun(tenant, job, r, Mono.empty()))
                .then();
    }

    private Mono<Void> cleanOnTarget(Tenant tenant, Job job, JobRun run, Mono<Void> otherwise) {
        if (StringUtils.isBlank(run.getDeviceId()) || this.deviceRepositoryAdapter == null) {
            return otherwise;
        }
        return this.deviceRepositoryAdapter.findDeviceById(tenant, run.getDeviceId())
                .map(Optional::of)
                .defaultIfEmpty(Optional.empty())
                .flatMap(device -> {
                    if (device.isPresent() && graal.systems.system.DeviceModes.isAgent(device.get())) {
                        if (this.edgeRunDispatcher == null) {
                            log.warn("Run {} killed on device agent {}: no edge component, no cancel command sent",
                                    run.getId(), run.getDeviceId());
                            return Mono.<Void>empty();
                        }
                        return this.edgeRunDispatcher.cancel(tenant, device.get(), job, run);
                    }
                    return otherwise;
                });
    }

    /**
     * The execution path of devices in agent mode (ADR 0085). Per FIELD and optional, like
     * {@code sqlJobRunner}: this manager's tests build it with its positional arguments.
     */
    @Setter
    @Autowired(required = false)
    @org.springframework.context.annotation.Lazy
    private graal.systems.system.adapter.EdgeRunDispatcherAdapter edgeRunDispatcher;

    /**
     * ADR 0101: STS armed AND {@code allow-untrusted} — an untrusted infrastructure receives the libraries and the
     * hadoop staging through bounded temporary credentials; these are no longer "tenant keys" to hold back.
     * Through a setter and optional (not through a field: {@code ModularityTest}): absent for the tests that build
     * this
     * manager by hand.
     */
    private graal.systems.core.storage.sts.RunStorageCredentials runStorageCredentials;

    @Autowired(required = false)
    public void setRunStorageCredentials(graal.systems.core.storage.sts.RunStorageCredentials runStorageCredentials) {
        this.runStorageCredentials = runStorageCredentials;
    }

    private boolean scopedTenantStorageOnUntrusted() {
        return this.runStorageCredentials != null && this.runStorageCredentials.allowsUntrusted();
    }

    private graal.systems.system.adapter.EdgeRunDispatcherAdapter edgeRunDispatcher() {
        if (this.edgeRunDispatcher == null) {
            throw StandardErrorCodes.EDGE_DISABLED.wrapAsException("no edge component in this process");
        }
        return this.edgeRunDispatcher;
    }

    @Override
    public Mono<Job> updateJob(Tenant tenant, Job oldJob, Job newJob) {
        // The refusal was BUILT then thrown away (`Mono.error(...)` as a statement, without `return`): a PATCH
        // changed the type silently, and absent options came out as an NPE, hence a 500 (2026-10-03,
        // NoDiscardedErrorTest).
        if (newJob.getOptions() == null) {
            return Mono.error(StandardErrorCodes.MISSING_PARAMETER.wrapAsException("options"));
        }
        if (oldJob.getOptions() != null && !oldJob.getOptions().getClass().equals(newJob.getOptions().getClass())) {
            return Mono.error(StandardErrorCodes.JOB_INVALID.wrapAsException("type can not be changed"));
        }
        Mono<Void> identity = java.util.Objects.equals(oldJob.getIdentityId(), newJob.getIdentityId())
                ? Mono.empty() : checkIdentityUse(tenant, newJob.getIdentityId());
        java.util.Map<String, String> revealed = new java.util.concurrent.ConcurrentHashMap<>();
        return refuseHadoopJobType(newJob).then(Mono.fromRunnable(() -> { HadoopAssess.normalize(newJob); HdfsCopy.normalize(newJob); IcebergMigration.normalize(newJob); Compare.normalize(newJob); KafkaMirror.normalize(newJob); })).then(checkMirrorStreams(tenant, newJob)).then(checkFileLibraryKeys(newJob)).then(checkSecretsNeedIdentity(newJob)).then(checkImage(tenant, newJob)).then(JobPlanning.checkCatchUp(newJob.getSchedule(), StandardErrorCodes.JOB_INVALID)).then(checkLowCodeCredentials(newJob)).then(checkSql(tenant, newJob)).then(identity).then(Mono.defer(() -> this.instanceTypeManagerInputPort.findInstanceTypes(tenant).collectMap(e -> e.getId())))
                .map(instanceTypes -> checkInstanceTypes(newJob, instanceTypes))
                .flatMap(instanceTypes -> this.rbacService.doIfAnyPermissions(tenant,
                        List.of(
                                Scope.of(CommonActions.JOB, oldJob.getId(), CommonActions.JOB_EDIT),
                                Scope.of(CommonActions.PROJECT, oldJob.getProjectId(), CommonActions.JOB_EDIT)
                        ),
                        // ADR 0109: the connections (bound, then cited) are only read AFTER the permission to edit the job
                        // (review of 2026-11-05): a reader learns nothing about a connection from a refused PATCH.
                        checkConnectionBindings(tenant, oldJob, newJob).then(checkNewProjectResources(tenant, oldJob, newJob))
                                .then(checkConnections(tenant, newJob))
                                .then(UserLabels.verify(newJob.getMetadata(), StandardErrorCodes.JOB_INVALID)).then(SlaValidation.verify(newJob.getSla(), StandardErrorCodes.JOB_INVALID))
                                .then(ScheduleTarget.check(this.rbacService, tenant, oldJob.getSchedule(), newJob.getSchedule(), StandardErrorCodes.JOB_INVALID))
                                // The `ai` type was never implemented: 501, after the permission (2026-10-19).
                                .then(graal.systems.system.domain.notifications.NotificationSecrets.refuseUnsupported(newJob.getNotifications())).then(Mono.zip(
                                        Mono.just(newJob),
                                        // The platform's own read, for the activity: editing the job asks nothing of its
                                        // project, and nothing of it is returned.
                                        this.projectRepositoryAdapter.findProjectById(tenant, oldJob.getProjectId())
                                ))
                                                    // TODO check that the type is not changed
                                .map(t2 -> {
                                    t2.getT1().setUpdated(this.instantFactory.now());
                                    SasGitPasswords.seal(this.secretStore, tenant, oldJob.getId(), t2.getT1());
                                    return t2;
                                })
                                .flatMap(t2 -> prepareNotifications(tenant, oldJob.getId(), oldJob.getNotifications(), t2.getT1().getNotifications(), revealed).thenReturn(t2))
                                .flatMap(t2 -> this.jobRepositoryAdapter.updateJob(tenant, t2.getT1()).thenReturn(t2))
                                // A PATCH of the `schedule` (MCP tool `schedule_job`) is taken into account HERE:
                                // the due time is recomputed from now, or removed if the job is no longer
                                // scheduled. Before R2.3, it was persisted then ignored.
                                .flatMap(t2 -> planify(tenant, t2.getT1()).thenReturn(t2))
                                .flatMap(t2 -> ReactiveSecurityContextHolder.getContext()
                                        .map(SecurityContext::getAuthentication)
                                        .flatMap(a -> {
                                            InternalAuthentication authentication = (InternalAuthentication) a;
                                            if (AuthenticationType.USER.equals(authentication.getType())) {
                                                return this.activityRepositoryAdapter.updateJob(tenant, authentication.getUser(), t2.getT2(), oldJob, t2.getT1())
                                                        .thenReturn(t2.getT1());
                                            }
                                            return Mono.just(t2.getT1());
                                        })
                                        .onErrorResume(e -> Mono.just(t2.getT1())))
                                .flatMap(j -> this.searchOperationAdapter.update(tenant, j).thenReturn(j))
                                // The created secrets are only put on the RESPONSE, after all writes.
                                .map(j -> graal.systems.system.domain.notifications.NotificationSecrets.reveal(j, j.getNotifications(), revealed))
                ));
    }

    /**
     * Bringing a secret or a connection of the project into a job takes {@code /project/read}, on top of the right to
     * edit the job. What the job already names stays.
     */
    private Mono<Void> checkNewProjectResources(Tenant tenant, Job oldJob, Job newJob) {
        return Mono.defer(() -> projectResources(oldJob).containsAll(projectResources(newJob))
                ? Mono.<Void>empty()
                : this.rbacService.doIfPermission(tenant, CommonActions.PROJECT, oldJob.getProjectId(),
                CommonActions.PROJECT_READ, Mono.<Void>empty()));
    }

    private static java.util.Set<String> projectResources(Job job) {
        java.util.Set<String> named = new java.util.HashSet<>();
        if (job.getSecrets() != null) {
            job.getSecrets().forEach(id -> named.add("secret " + id));
        }
        graal.systems.system.ConnectionBindingRules.connectionIds(job.getOptions())
                .forEach(id -> named.add("connection " + id));
        if (job.getOptions() instanceof graal.systems.system.SqoopOptions sqoop
                && StringUtils.isNotBlank(sqoop.getConnectionId())) {
            named.add("connection " + sqoop.getConnectionId().strip());
        }
        return named;
    }

    @Override
    public Mono<RunStats> getStatsByJobId(Tenant tenant, Job job) {
        return this.rbacService.doIfAnyPermissions(tenant, List.of(
                        Scope.of(CommonActions.JOB, job.getId(), CommonActions.JOB_READ),
                        Scope.of(CommonActions.PROJECT, job.getProjectId(), CommonActions.JOB_READ)
                ),
                this.jobRepositoryAdapter.getStatsByJobId(tenant, job.getId())
        );
    }

    @Transactional(readOnly = true)
    @Override
    public Flux<Job> findAllJobs(Tenant tenant, Optional<String> type) {
        // Read whole before the rights are asked: both go through the one connection of the transaction.
        return this.jobRepositoryAdapter.findJobsWithUserScope(tenant, type).collectList().flatMapMany(Flux::fromIterable)
                .filterWhen(i -> this.rbacService.hasAnyPermissions(tenant,
                        List.of(
                                Scope.of(CommonActions.JOB, i.getId(), CommonActions.JOB_READ),
                                Scope.of(CommonActions.PROJECT, i.getProjectId(), CommonActions.JOB_READ)
                        )));
    }

    @Transactional(readOnly = true)
    @Override
    public Mono<Page<Job>> findJobs(Tenant tenant, Optional<String> type, Pageable pageRequest) {
        return this.jobRepositoryAdapter.findJobsWithUserScope(tenant, type, pageRequest)
                .flatMap(i -> Flux.fromIterable(i.getContent())
                        .filterWhen(r -> this.rbacService.hasAnyPermissions(tenant,
                                List.of(
                                        Scope.of(CommonActions.JOB, r.getId(), CommonActions.JOB_READ),
                                        Scope.of(CommonActions.PROJECT, r.getProjectId(), CommonActions.JOB_READ)
                                )))
                        .collectList()
                        .map(r -> new PageImpl<>(r, i.getPageable(), i.getTotalElements())));
    }

    @Override
    public Mono<Page<Job>> findJobsByProject(Tenant tenant, Project project, Optional<String> type, Pageable pageRequest) {
        return this.jobRepositoryAdapter.findJobsWithUserScopeByProject(tenant, project, type, pageRequest)
                .flatMap(i -> Flux.fromIterable(i.getContent())
                        .filterWhen(r -> this.rbacService.hasAnyPermissions(tenant,
                                List.of(
                                        Scope.of(CommonActions.JOB, r.getId(), CommonActions.JOB_READ),
                                        Scope.of(CommonActions.PROJECT, r.getProjectId(), CommonActions.JOB_READ)
                                )))
                        .collectList()
                        .map(r -> new PageImpl<>(r, i.getPageable(), i.getTotalElements())));
    }

    @Transactional(readOnly = true)
    @Override
    public Flux<RunWithJob> findLatestRuns(Tenant tenant, Integer number, Optional<String> status, Optional<String> externalRef) {
        return this.jobRepositoryAdapter.findLatestRunsWithUserScope(tenant, number * 10, status, externalRef) // TODO x10...
                .filterWhen(i -> this.rbacService.hasAnyPermissions(tenant,
                        List.of(
                                Scope.of(CommonActions.JOB, i.getJob().getId(), CommonActions.JOB_READ),
                                Scope.of(CommonActions.PROJECT, i.getJob().getProjectId(), CommonActions.JOB_READ)
                        )))
                .take(number);
    }

    @Transactional(readOnly = true)
    @Override
    public Flux<RunWithJob> findLatestRunsByProject(Tenant tenant, Project project, Integer number, Optional<String> status, Optional<String> externalRef) {
        return this.jobRepositoryAdapter.findLatestRunsByProjectWithUserScope(tenant, project, number * 10, status, externalRef) // TODO x10...
                .filterWhen(i -> this.rbacService.hasAnyPermissions(tenant,
                        List.of(
                                Scope.of(CommonActions.JOB, i.getJob().getId(), CommonActions.JOB_READ),
                                Scope.of(CommonActions.PROJECT, i.getJob().getProjectId(), CommonActions.JOB_READ)
                        )))
                .take(number);
    }

    @Transactional(readOnly = true)
    @Override
    public Mono<Job> findJobByJobId(Tenant tenant, String jobId) {
        Mono<Job> job = internalFindJobById(tenant, jobId);
        return job.flatMap(j -> this.rbacService.doIfAnyPermissions(tenant,
                List.of(
                        Scope.of(CommonActions.PROJECT, j.getProjectId(), CommonActions.PROJECT_READ),
                        Scope.of(CommonActions.JOB, j.getId(), CommonActions.JOB_READ)
                ),
                Mono.just(j)));
    }

    private Mono<Job> internalFindJobById(Tenant tenant, String jobId) {
        Mono<Job> job = this.jobRepositoryAdapter.findJobByJobId(tenant, jobId).map(m -> {
            // Enrich with schedule informations
            if (m.getMetadata() == null) {
                m.setMetadata(new Metadata());
            }
//            m.getMetadata().any().putAll(this.jobSchedulerAdapter.scheduleInfo(tenant, m));
            return m;
        });
        return job;
    }

    /**
     * The run lifecycle metrics ({@code graal.runs.launched}, and {@code graal.runs.finished}
     * for a stop). Through a setter and optional, like {@link #deviceApiserverPolicy}: this
     * manager's tests build it with its positional arguments, and then record nothing.
     */
    private RunMetrics runMetrics = new RunMetrics(null);

    @Autowired(required = false)
    public void setMeterRegistry(MeterRegistry meterRegistry) {
        this.runMetrics = new RunMetrics(meterRegistry);
    }

    /** The {@code graal.trace.run.launch} span; optional (hand-built tests: no span). */
    private ObservationRegistry observationRegistry = ObservationRegistry.NOOP;

    @Autowired(required = false)
    public void setObservationRegistry(ObservationRegistry observationRegistry) {
        this.observationRegistry = observationRegistry;
    }

    /**
     * A run launch, counted ONCE per call in {@code graal.runs.launched}: {@code scheduled}
     * (sent to the scheduler), {@code rejected} (explicit refusal: parameter, permission, quota, disabled
     * feature, job not found), {@code error} (the rest). The type is the job's, once read.
     */
    @Transactional
    @Override
    public Mono<JobRun> createRunForJob(Tenant tenant, String jobId, JobRun jobRun) {
        AtomicReference<String> type = new AtomicReference<>(GraalMeter.UNKNOWN);
        // Launch span: type as a low-cardinality attribute; tenant, job and run as
        // span attributes only. The TRACEPARENT put in the run's pod (RunTelemetry) is that of a child
        // span of this one.
        return GraalObservations.observe(this.observationRegistry, GraalObservations.RUN_LAUNCH, "run launch",
                KeyValues.empty(),
                KeyValues.of(GraalObservations.kv(GraalObservations.TENANT_ID, tenant == null ? null : tenant.getId()),
                        GraalObservations.kv(GraalObservations.JOB_ID, jobId)),
                (observation, run) -> observation.highCardinalityKeyValue(GraalObservations.kv(GraalObservations.RUN_ID, run.getId())),
                observation -> observation.lowCardinalityKeyValue(GraalObservations.kv("graal.run.type", type.get())),
                () -> this.runMetrics.countLaunch(type::get, launchRun(tenant, jobId, jobRun, type)));
    }

    private Mono<JobRun> launchRun(Tenant tenant, String jobId, JobRun jobRun, AtomicReference<String> launchedType) {
        // The external reference is bounded BEFORE any write (the API already checks it: this guardrail covers
        // the other callers).
        try {
            ExternalRefs.check(jobRun.getExternalRef());
        } catch (RuntimeException invalid) {
            return Mono.error(invalid);
        }
        Instant now = this.instantFactory.now();
        jobRun.setUpdated(now);
        jobRun.setCreated(now);

        String infrastructureId = jobRun.getInfrastructureId();
        String deviceId = jobRun.getDeviceId();

        Scope scope;
        Mono<? extends WithTargetAndMetadata> withTargetAndMetadata;
        if (StringUtils.isNotBlank(infrastructureId)) {
            scope = Scope.of(CommonActions.INFRASTRUCTURE, infrastructureId, CommonActions.INFRASTRUCTURE_READ);
            withTargetAndMetadata = this.infrastructureRepositoryAdapter.findInfrastructureById(tenant, infrastructureId);
        } else if (StringUtils.isNotBlank(deviceId)) {
            scope = Scope.of(CommonActions.DEVICE, deviceId, CommonActions.DEVICE_READ);
            withTargetAndMetadata = deviceReadyForRun(this.deviceRepositoryAdapter.findDeviceById(tenant, deviceId), deviceId, this.deviceApiserverPolicy);
        } else {
            // A 500 `UNKNOWN` with the real reason only in the log: this is blocker no. 1
            // of act 7 (the MCP tool `run_job` could not guess that a parameter was missing —
            // docs/handoff/J3-15.md §2). `MISSING_PARAMETER` returns a 400 that NAMES the field, and
            // fills `errors[].field` (ADR 0014 §1) so that the console points to it.
            return Mono.error(StandardErrorCodes.MISSING_PARAMETER.wrapAsException("infrastructure_id"));
        }

        return
                ReactiveSecurityContextHolder.getContext()
                        .map(SecurityContext::getAuthentication)
                        .flatMap(a ->
                                this.rbacService.doIfPermission(tenant,
                                        scope,
                                        Mono.zip(
                                                        withTargetAndMetadata,
                                                        this.firewallRegistryAdapter.findFirewallRules(tenant.getId()).collectList(),
                                                        checkPaymentMethodAndCosts(tenant)
                                                )
                                                .flatMap(tuple3 -> {
                                                            if (tuple3.getT1() instanceof Infrastructure infrastructure) {
                                                                return this.publicIpServiceManager.findAnyPublicIpsForServiceAndRegion(infrastructure.getType(), infrastructure.getLocation())
                                                                        .map(p -> Tuples.of(tuple3.getT1(), tuple3.getT2(), p))
                                                                        .defaultIfEmpty(Tuples.of(tuple3.getT1(), tuple3.getT2(), List.of()));
                                                            }
                                                            return Mono.just(Tuples.of(tuple3.getT1(), tuple3.getT2(), List.<ServiceProviderIpRange>of()));
                                                        }
                                                )
                                                .flatMap(tuple3 -> {
                                                    WithTargetAndMetadata targetAndMetadata = tuple3.getT1();

                                                    List<FirewallRule> publicIpRanges = tuple3.getT3().stream()
                                                            .map(p -> {
                                                                FirewallRule rule = new FirewallRule();
                                                                rule.setType("egress");
                                                                rule.setTarget(p.getPrefix());
                                                                rule.setProtocol("TCP");
                                                                return rule;
                                                            })
                                                            .collect(Collectors.toList());

                                                    List<FirewallRule> firewallRules = tuple3.getT2().stream()
                                                            .filter(firewallRule -> "egress".equalsIgnoreCase(firewallRule.getType()))
                                                            .collect(Collectors.toList());
                                                    firewallRules.addAll(publicIpRanges);

                                                    return this.internalFindJobById(tenant, jobId)
                                                            .doOnNext(j -> launchedType.set(RunMetrics.type(j)))
                                                            // ADR 0097: the build job of a runtime is only launched through
                                                            // PATCH /runtimes/{id}/builds (RuntimeManager), never through POST …/runs.
                                                            .flatMap(j -> j.getOptions() instanceof RuntimeOptions
                                                                    ? refuseOutsideRuntimeBuilds().thenReturn(j) : Mono.just(j))
                                                            // Raw hadoop type disabled (2026-11-03): 501 before the run is created.
                                                            .flatMap(j -> refuseHadoopJobType(j).thenReturn(j))
                                                            // ADR 0071, addendum of 2026-11-04: the connection test job is
                                                            // ONLY started by the test manager, in its canonical form.
                                                            .flatMap(JobManager::connectionTestLaunch)
                                                            // Lot L07 (F2.4): a PREVIEW launches the job with a reduced
                                                            // definition (ancestors of the step + `preview` task), put in the
                                                            // Reactor context by createPreviewRun — in memory only,
                                                            // the stored job does not change; everything else (permissions, quotas,
                                                            // secrets, egress, freezing) is the path of an ordinary run.
                                                            .flatMap(j -> Mono.deferContextual(ctx -> {
                                                                ctx.<PreviewOverride>getOrEmpty(PreviewOverride.class).ifPresent(o -> {
                                                                    if (j.getOptions() instanceof LowCodeOptions lowCode) {
                                                                        lowCode.setDefinition(o.definition());
                                                                        lowCode.setMode(o.mode());
                                                                    }
                                                                });
                                                                return Mono.just(j);
                                                            }))
                                                            // ANY, not ALL. Requiring `/run/create` on the project AND on the job
                                                            // made launching impossible for everyone except a
                                                            // Tenant Administrator: `Project Owner` carries `/run/*` on its
                                                            // PROJECT and nothing on a job it did not create, `Job Owner` carries
                                                            // `/run/*` on ITS job and nothing on the project. No role of the
                                                            // catalog satisfies both. Measurement of 2026-09-26, account
                                                            // `agent-mcp` of the energie-demo tenant:
                                                            //   POST /jobs/{id}/runs -> 400 UNAUTHORIZED
                                                            //   "/run/create on project 30070f44…/run/create on job 76a8339c…"
                                                            // This is the blocker of acts 4 (claire launches the job) and 7
                                                            // (the agent launches it) — docs/handoff/J3-15.md §1ter, where it was
                                                            // attributed to the role catalog.
                                                            // The error message itself says "at one of the following
                                                            // action": the conjunction was never intended.
                                                            .flatMap(j -> this.rbacService.doIfAnyPermissions(tenant,
                                                                    List.of(
                                                                            Scope.of(CommonActions.PROJECT, j.getProjectId(), CommonActions.RUN_CREATE),
                                                                            Scope.of(CommonActions.JOB, j.getId(), CommonActions.RUN_CREATE)
                                                                    ),
                                                                    UserLabels.verify(jobRun.getMetadata(), StandardErrorCodes.JOB_INVALID)
                                                                            .then(Mono.defer(() -> createRun(tenant, a, jobRun, targetAndMetadata, j, firewallRules))))
                                                            );
                                                })
                                )
                        );
    }

    /**
     * A device can only receive a run once its cluster is declared (ADR 0027): enrolled but
     * without {@code target.kubeconfig}, the scheduler hit a {@code null} (anonymous 500). An
     * unknown device returns 400 {@code DEVICE_NOT_FOUND}, not an empty {@code Mono}.
     */
    static Mono<Device> deviceReadyForRun(Mono<Device> device, String deviceId, DeviceApiserverPolicy policy) {
        return device
                .switchIfEmpty(Mono.error(() -> StandardErrorCodes.DEVICE_NOT_FOUND.wrapAsException(deviceId)))
                .flatMap(d -> {
                    if (graal.systems.system.DeviceModes.isAgent(d)) {
                        // ADR 0085: an agent device has neither kubeconfig nor apiserver; what may be sent
                        // to it is decided by the edge path (EdgeRunDispatcherAdapter#refusal).
                        return Mono.just(d);
                    }
                    if (!(d.getTarget() instanceof KubernetesTarget target)) {
                        return Mono.error(StandardErrorCodes.DEVICE_NOT_READY.wrapAsException(deviceId));
                    }
                    // Checked again on EVERY run (review of 2026-10-01, point 2): the allowlist may have
                    // changed since the write, and a hostname is resolved again here.
                    // Without a policy (badly mounted context), NO run goes to a device (review N4).
                    Optional<String> refusal = policy == null
                            ? Optional.of("no device apiserver policy in this process: runs to devices are refused")
                            : policy.violation(target.getKubeconfig());
                    return refusal.<Mono<Device>>map(r -> Mono.error(StandardErrorCodes.INVALID_DEVICE_TARGET.wrapAsException(r)))
                            .orElseGet(() -> Mono.just(d));
                });
    }

    /**
     * Where a device may send graal-api (ADR 0027). Per FIELD and optional: this
     * manager's tests build it with its positional arguments.
     */
    @Setter
    @Autowired(required = false)
    private DeviceApiserverPolicy deviceApiserverPolicy;

    /** Seals the git password of a sas job ({@link SasGitPasswords}); injected by SETTER (no injected field: ModularityTest). */
    private graal.systems.core.adapter.TenantSecretStore secretStore;

    @Autowired(required = false)
    public void setSecretStore(graal.systems.core.adapter.TenantSecretStore secretStore) {
        this.secretStore = secretStore;
    }

    /**
     * Payment method guard — S3, mandatory fix of the plan ({@code docs/relaunch-plan.md}
     * §2: "payment method gate disabled by config in JobManager, around l.308").
     *
     * <p>The legacy required a valid payment method before EVERY run launch, with
     * no switch whatsoever: {@code findFavoriteOrRandomValidPaymentMethod} empty ⇒
     * {@code NO_VALID_PAYMENT_METHOD}. The v1 scope removes Stripe and billing; the
     * only remaining adapter is a Feign client looping back to itself. As it stood, every run
     * failed — the guard was not "disabled by config", it was <strong>armed with no
     * way of disarming it</strong>, on a feature that no longer exists.</p>
     *
     * <p>It therefore becomes an explicit flag, <strong>{@code false} by default</strong>,
     * like the rest of the table of {@code backend/FLAGS.md}. The day billing comes back,
     * one line of configuration rearms it, and the check code has not moved.</p>
     */
    protected Mono<Boolean> checkPaymentMethodAndCosts(Tenant tenant) {
        if (!this.paymentMethodGateEnabled) {
            return Mono.just(true);
        }
        return this.paymentMethodRepositoryAdapter.findFavoriteOrRandomValidPaymentMethod(tenant)
                .map(pm -> {
                    log.debug("Using payment method {}", pm);
                    return Boolean.TRUE;
                })
                .switchIfEmpty(Mono.error(StandardErrorCodes.NO_VALID_PAYMENT_METHOD.wrapAsException()));
    }

    /** Lot L07 (F2.4): the definition and mode of a PREVIEW run, in the Reactor context. */
    public record PreviewOverride(tools.jackson.databind.JsonNode definition, String mode) {
    }

    @Override
    public Mono<JobRun> createPreviewRun(Tenant tenant, String jobId, JobRun jobRun, tools.jackson.databind.JsonNode definition, String mode) {
        return createRunForJob(tenant, jobId, jobRun)
                .contextWrite(ctx -> ctx.put(PreviewOverride.class, new PreviewOverride(definition, mode)));
    }

    /**
     * The name given to a run that the caller has not named: the job name, then the instant in
     * UTC to the second. Readable in the list of executions, and enough to distinguish two
     * launches of the same job — the column has no uniqueness constraint.
     */
    static String defaultRunName(String launched, Instant now) {
        String base = StringUtils.isBlank(launched) ? "run" : launched.trim();
        return base + " " + now.truncatedTo(ChronoUnit.SECONDS).toString().replace("T", " ").replace("Z", "") + " UTC";
    }

    /**
     * What a run may take with it to a DEVICE (ADR 0027, ADR 0025 "external cluster", security
     * review of 2026-10-01 point 3). A device's cluster is controlled by a member of the
     * tenant: the run's Secret is readable there by them.
     * <ul>
     *   <li>a file library or a low-code S3 source would require the TENANT's RGW keys
     *       (all its buckets, with write access): never to a device, trusted or not;</li>
     *   <li>the job identity (its client secret): only to a device marked {@code trusted}
     *       by the platform administrator.</li>
     * </ul>
     */
    static Optional<InternalException> deviceRunViolation(Device device, Job job) {
        return deviceRunViolation(device, job, null);
    }

    /** With the tenant: a hadoop job on its S3 datalake also takes its keys with it (counter-review of 2026-10-24, C). */
    static Optional<InternalException> deviceRunViolation(Device device, Job job, Tenant tenant) {
        if (UntrustedClusters.carriesObjectStorageKeys(job)) {
            return Optional.of(StandardErrorCodes.DEVICE_S3_UNSUPPORTED.wrapAsException(device.getId()));
        }
        if (!device.isTrusted() && carriesSecretsForTrustedTargets(job)) {
            return Optional.of(StandardErrorCodes.DEVICE_NOT_TRUSTED.wrapAsException(device.getId()));
        }
        return Optional.empty();
    }

    static boolean carriesSecretsForTrustedTargets(Job job) {
        return UntrustedClusters.carriesSecretsForTrustedTargets(job);
    }

    static boolean carriesObjectStorageKeys(Job job) {
        return UntrustedClusters.carriesObjectStorageKeys(job);
    }

    private Mono<JobRun> createRun(Tenant tenant, Authentication a, JobRun jobRun, WithTargetAndMetadata withTargetAndMetadata, Job job, List<FirewallRule> firewallRules) {
        if (withTargetAndMetadata instanceof Device device && graal.systems.system.DeviceModes.isAgent(device)) {
            // ADR 0085: an agent device NEVER receives an identity, a secret or registry
            // credentials in v1, trusted or not — explicit refusal (DEVICE_IDENTITY_UNSUPPORTED), just as
            // deviceRunViolation refuses rather than omits. File libraries, for their part, go
            // INSIDE the signed command: the tenant's S3 keys stay on the platform.
            Optional<RuntimeException> refused = this.edgeRunDispatcher == null
                    ? Optional.of(StandardErrorCodes.EDGE_DISABLED.wrapAsException("no edge component in this process"))
                    : this.edgeRunDispatcher.refusal(device, job);
            if (refused.isPresent()) {
                return Mono.error(refused.get());
            }
        } else if (withTargetAndMetadata instanceof Device device) {
            Optional<InternalException> refused = deviceRunViolation(device, job, tenant);
            if (refused.isPresent()) {
                return Mono.error(refused.get());
            }
        } else if (withTargetAndMetadata instanceof Infrastructure infrastructure) {
            // Review of 2026-10-24 (ADR 0025): an infrastructure whose target was written by a tenant
            // administrator points to a cluster they control — same rule as an UNTRUSTED device, explicit refusal.
            Optional<InternalException> refused = UntrustedClusters.infrastructureRunViolation(infrastructure, job, tenant,
                    scopedTenantStorageOnUntrusted());
            if (refused.isPresent()) {
                return Mono.error(refused.get());
            }
        }
        return this.instanceTypeManagerInputPort.findInstanceTypes(tenant).collectMap(InstanceType::getId)
                .flatMap(catalogue -> {
                    RuntimeException refused = RunLaunchChecks.refusal(jobRun, withTargetAndMetadata, job, catalogue);
                    if (refused != null) {
                        return Mono.error(refused);
                    }
                    // The type chosen at launch replaces the job's for THIS run (lot L05, F4.2):
                    // enrichers (quota), scheduler (pod limits) and usage all see it.
                    RunInstanceType.applyTo(job, jobRun);
                    // The compute guardrails of an agent policy (2026-12-05): types, duration, concurrency,
                    // spending — BEFORE any write. The imposed deadline only applies to THIS run (job in memory).
                    return guardLaunch(tenant, job, jobRun)
                            .then(Mono.defer(() -> createCheckedRun(tenant, a, jobRun, withTargetAndMetadata, job, firewallRules)));
                });
    }

    /**
     * The launch guardrail set by the agent policy bridge (absent: nothing). A refusal is an explicit error;
     * otherwise the deadline it imposes, shorter than the job's, becomes the run's: the scheduler cuts the run at
     * this deadline ({@code activeDeadlineSeconds}). The stored job does not change.
     */
    Mono<Void> guardLaunch(Tenant tenant, Job job, JobRun jobRun) {
        if (this.runLaunchGuard == null) {
            return Mono.empty();
        }
        return this.runLaunchGuard.check(tenant, job, jobRun)
                .doOnNext(job::setTimeoutSeconds)
                .then();
    }

    /** The launch guardrail (agent policies); absent in the tests that build the manager by hand. */
    @Setter
    @Autowired(required = false)
    private graal.systems.system.adapter.RunLaunchGuardAdapter runLaunchGuard;

    private Mono<JobRun> createCheckedRun(Tenant tenant, Authentication a, JobRun jobRun, WithTargetAndMetadata withTargetAndMetadata, Job job, List<FirewallRule> firewallRules) {
        // The id of a run launched under `Idempotency-Key` is assigned BEFORE creation (IdempotentCreationManager):
        // that is what allows a replay to find the run again. Without a key, a random UUID, as always.
        return Mono.deferContextual(context -> createCheckedRun(tenant, a, jobRun, withTargetAndMetadata, job, firewallRules,
                IdempotentCreation.idFrom(context)));
    }

    private Mono<JobRun> createCheckedRun(Tenant tenant, Authentication a, JobRun jobRun, WithTargetAndMetadata withTargetAndMetadata, Job job, List<FirewallRule> firewallRules, String runId) {
        jobRun.setStatus("unknown");
        // #1048: the reason for a failure is written by the server at the end of the run, never set at launch.
        if (jobRun.getMetadata() != null) {
            jobRun.getMetadata().any().remove(graal.systems.system.RunFailures.RUN_METADATA);
        }

        jobRun.setId(runId);
        jobRun.setJobId(job.getId());
        jobRun.setProjectId(job.getProjectId());

        // `s_system.run.name` is NOT NULL in the database and OPTIONAL in the contract. Without a name, the request
        // hit `IllegalArgumentException: Value for parameter name must not be null` —
        // returned to the client as a 500 `UNKNOWN` (same family as tenant.name / tenant.email, measurement
        // of 2026-09-26). A run name is DERIVED, so the call is not refused: it is named,
        // as the console will display it. Clients that made one up (the MCP tool
        // `run_job`) keep imposing theirs.
        if (StringUtils.isBlank(jobRun.getName())) {
            // `created` has just been set by createRunForJob; the fallback covers the other callers.
            jobRun.setName(defaultRunName(job.getName(), jobRun.getCreated() == null ? this.instantFactory.now() : jobRun.getCreated()));
        }

        InternalAuthentication authentication = (InternalAuthentication) a;
        if (AuthenticationType.USER.equals(authentication.getType())) {
            jobRun.setOwner(authentication.getUser().getId());
        } else if (AuthenticationType.CLIENT.equals(authentication.getType())) {
            Mono<JobRun> refused = checkClientOwner(authentication, jobRun.getOwner());
            if (refused != null) {
                return refused;
            }
        }

        Mono<Tuple3<Project, Job, JobRun>> just = refuseHadoopJobType(job).then(this.projectRepositoryAdapter.findProjectById(tenant, job.getProjectId()))
                .map(p -> Tuples.of(p, job, jobRun));
        for (RunEnricher runEnricher : this.runEnrichers) {
            if (runEnricher.isSupported(tenant, withTargetAndMetadata)) {
                just = just.flatMap(t3 -> runEnricher.verifyAndPrepareForRun(tenant, t3.getT2(), t3.getT3())
                        .map(temp -> Tuples.of(t3.getT1(), temp.getT1(), temp.getT2())));
            }
        }
        if (job.getOptions() instanceof LowCodeOptions options) {
            // A job written before the fix may still carry keys: it does not go to a pod.
            just = checkLowCodeCredentials(job).then(just);
            just = just.flatMap(t2 -> this.codeVerifierAdapter.verify(tenant, "etl", options.getMode(), options.getDefinition().toPrettyString()).thenReturn(t2));
        }

        return just
                // Review of 2026-09-30, point 3: the low-code definition is FROZEN in the run (fingerprint,
                // identity, mode); the init-container receives the code of THAT version, not of the
                // current definition of the job, which its author may have changed since the launch.
                .doOnNext(t3 -> freezeLowCodeDefinition(t3.getT2(), t3.getT3()))
                // Point 6: we freeze AND launch the SAME job object (that of the enrichers, t3.getT2()):
                // the S3 keys are resolved on the definition that is frozen, not on another copy.
                .flatMap(t3 -> this.jobRepositoryAdapter.createRunForJob(tenant, t3.getT2(), t3.getT3())
                        .flatMap(res -> t3.getT2().getOptions() instanceof SqlOptions
                                // F3.3 (lot L05): a SQL job does not go through the Kubernetes scheduler.
                                ? sqlJobRunner().prepare(tenant, t3.getT2(), res)
                                // ADR 0085: neither does an agent device — signed command in the outbox.
                                : withTargetAndMetadata instanceof Device device && graal.systems.system.DeviceModes.isAgent(device)
                                ? edgeRunDispatcher().dispatch(tenant, device, t3.getT2(), res)
                                : this.jobSchedulerAdapter.run(tenant, t3.getT2(), res, firewallRules))
                        // TODO
                        .flatMap(res -> this.jobRepositoryAdapter.updateRun(tenant, job, res).map(r -> Tuples.of(job, r)))
                        // The run is written (status `running`): the SQL execution can start, its
                        // events will no longer be overwritten by this write.
                        .doOnNext(r -> {
                            if (t3.getT2().getOptions() instanceof SqlOptions) {
                                sqlJobRunner().start(tenant, t3.getT2(), r.getT2());
                            }
                        })
                        // ADR 0085: likewise, the edge command only goes once the `pending` status is written —
                        // a device event faster than this write would be overwritten by it.
                        .flatMap(r -> withTargetAndMetadata instanceof Device device && graal.systems.system.DeviceModes.isAgent(device)
                                ? edgeRunDispatcher().release(tenant, device, r.getT2()).thenReturn(r)
                                : Mono.just(r))
                        .flatMap(r -> Mono.defer(() -> {
                                    if (AuthenticationType.USER.equals(authentication.getType())) {
                                        if (withTargetAndMetadata instanceof Infrastructure infrastructure) {
                                            return this.activityRepositoryAdapter.createJobRun(tenant, authentication.getUser(), t3.getT1(), job, jobRun, infrastructure)
                                                    .thenReturn(r);
                                        } else if (withTargetAndMetadata instanceof Device device) {
                                            return this.activityRepositoryAdapter.createJobRun(tenant, authentication.getUser(), t3.getT1(), job, jobRun, device)
                                                    .thenReturn(r);
                                        }
                                    }
                                    return Mono.just(r);
                                })
                                .onErrorResume(e -> Mono.just(r)))
                        .flatMap(fixMissingStatus(tenant)))
                ;
    }

    @Transactional(readOnly = true)
    @Override
    public Flux<JobRun> findRunsByJobId(Tenant tenant, String jobId) {
        // `findJobByJobId` returns an EMPTY Mono for an unknown job, and a flatMapMany on empty returns
        // an empty list: the route therefore answered `200 []` for an id that does not exist —
        // "no run" and "no job" became indistinguishable (measured by workstream 15,
        // docs/handoff/J3-15.md §2). An agent probing a run can conclude nothing from it.
        return this.findJobByJobId(tenant, jobId)
                .switchIfEmpty(Mono.error(() -> StandardErrorCodes.JOB_NOT_FOUND.wrapAsException(jobId)))
                .flatMapMany(j -> this.jobRepositoryAdapter.findRunsByJobId(tenant, j).map(r -> Tuples.of(j, r)))
                .flatMap(fixMissingStatus(tenant));
    }

    /**
     * The status returned for a run still {@code unknown} according to its Kubernetes Job (read only, nothing is
     * written).
     * Run follow-up active (2026-11-26): a finished Job is returned as {@code running} — the run is {@code complete}
     * or
     * {@code failed} only once the end event is written, with its results ({@code EventManager#statusOf}); a client
     * that read the results at the first terminal status missed them. Follow-up disabled
     * ({@code graal.run.watcher.enabled=false}): this probe is the only source of the status, returned as is.
     * Visible for tests.
     */
    static String remoteStatus(String remote, boolean watcherEnabled) {
        return watcherEnabled && graal.systems.system.RunStatuses.isTerminal(remote) ? "running" : remote;
    }

    private Function<Tuple2<Job, JobRun>, Mono<? extends JobRun>> fixMissingStatus(Tenant tenant) {
        return t -> {
            if ("unknown".equalsIgnoreCase(t.getT2().getStatus())) {
                return this.jobSchedulerAdapter.findRemoteStatusByJobAndRun(tenant, t.getT1(), t.getT2())
                        .map(s -> {
                            t.getT2().setStatus(remoteStatus(s, this.runWatcherEnabled));
                            if (t.getT2().getMetadata() == null) {
                                t.getT2().setMetadata(new Metadata());
                            }
                            t.getT2().getMetadata().set("remote_status", "true");
                            return t.getT2();
                        })
                        ;
            }
            return Mono.just(t.getT2());
        };
    }

    @Override
    public Mono<JobRun> findRunByJobIdAndRunId(Tenant tenant, String jobId, String runId) {
        return this.findJobByJobId(tenant, jobId)
                .flatMap(j -> this.jobRepositoryAdapter.findRunByJobIdAndRunId(tenant, jobId, runId)
                        .map(r -> {
                            // A service on a device (ADR 0085) has neither metadata nor infrastructure: no public
                            // URL, and above all no NullPointerException (GET and PATCH of the run as 500).
                            if (j.isContinuous() && StringUtils.isNotBlank(r.getInfrastructureId())) {
                                if (r.getMetadata() == null) {
                                    r.setMetadata(new Metadata());
                                }
                                String key = Utils.sig40(jobId, runId);
                                r.getMetadata().any().put("public-url", this.sharedPublicUrlsUtils.getUrlFromInfrastructureWithPrefix(tenant.getId(), r.getInfrastructureId(), key));
                            }
                            return Tuples.of(j, r);
                        }))
                .flatMap(fixMissingStatus(tenant));
    }

    /**
     * The SQL job (F3.3, lot L05): per FIELD and optional, like {@link #deviceApiserverPolicy} — this
     * manager's tests build it with its positional arguments.
     */
    @Setter
    @Autowired(required = false)
    @org.springframework.context.annotation.Lazy
    private SqlJobRunner sqlJobRunner;

    private SqlJobRunner sqlJobRunner() {
        if (this.sqlJobRunner == null) {
            throw new FeatureDisabledException("job.sql");
        }
        return this.sqlJobRunner;
    }

    private Mono<Void> checkSql(Tenant tenant, Job job) {
        if (job == null || !(job.getOptions() instanceof SqlOptions)) {
            return Mono.empty();
        }
        return Mono.defer(() -> sqlJobRunner().checkDefinition(tenant, job));
    }

    /** An optional instance type: absent, nothing; named, it must exist. */
    private static void checkOptionalInstanceType(Map<String, InstanceType> instanceTypes, String instanceType) {
        if (StringUtils.isNotBlank(instanceType) && !instanceTypes.containsKey(instanceType)) {
            throw StandardErrorCodes.INSTANCE_TYPE_NOT_FOUND.wrapAsException(instanceType);
        }
    }

    /**
     * A {@code file} library without a key: 400 {@code MISSING_PARAMETER} naming the field, when the job is written.
     * Before (measured on 2026-10-29), the job was saved, and it was its LAUNCH that came out as an anonymous 500
     * ("Key cannot be empty", S3 SDK) — the case of a client that puts in the key returned by a failed upload.
     */
    static Mono<Void> checkFileLibraryKeys(Job job) {
        List<graal.systems.system.Library> libraries = job.getLibraries();
        if (libraries == null) {
            return Mono.empty();
        }
        for (int i = 0; i < libraries.size(); i++) {
            if (libraries.get(i) instanceof graal.systems.system.FileLibrary file && StringUtils.isBlank(file.getKey())) {
                return Mono.error(StandardErrorCodes.MISSING_PARAMETER.wrapAsException("libraries[" + i + "].key"));
            }
        }
        return Mono.empty();
    }

    private static void checkInstanceType(Map<String, InstanceType> instanceTypes, String instanceType, String parameter) {
        if (StringUtils.isBlank(instanceType)) {
            throw StandardErrorCodes.MISSING_PARAMETER.wrapAsException(parameter);
        }
        if (!instanceTypes.containsKey(instanceType)) {
            throw StandardErrorCodes.INSTANCE_TYPE_NOT_FOUND.wrapAsException(instanceType);
        }
    }

    @Transactional
    @Override
    public Mono<Job> createJob(Tenant tenant, Project project, Job job) {
        // The project BEFORE the checks: the connections one (options.connections) reads the connections of the
        // job's project. Set only further down, every creation that cited a connection came out as a 400
        // MISSING_PARAMETER project_id (measured on 2026-10-21, dev/smoke/client360.sh).
        job.setProjectId(project.getId());
        java.util.Map<String, String> revealed = new java.util.concurrent.ConcurrentHashMap<>();
        return refuseHadoopJobType(job).then(Mono.fromRunnable(() -> { HadoopAssess.normalize(job); HdfsCopy.normalize(job); IcebergMigration.normalize(job); Compare.normalize(job); KafkaMirror.normalize(job); })).then(checkMirrorStreams(tenant, job)).then(graal.systems.system.domain.notifications.NotificationSecrets.refuseUnsupported(job.getNotifications())).then(checkFileLibraryKeys(job)).then(checkSecretsNeedIdentity(job)).then(checkConnectionBindings(tenant, null, job)).then(checkDockerImage(tenant, job)).then(JobPlanning.checkCatchUp(job.getSchedule(), StandardErrorCodes.JOB_INVALID)).then(checkLowCodeCredentials(job)).then(checkSql(tenant, job)).then(checkIdentityUse(tenant, job.getIdentityId())).then(ScheduleTarget.check(this.rbacService, tenant, null, job.getSchedule(), StandardErrorCodes.JOB_INVALID)).then(UserLabels.verify(job.getMetadata(), StandardErrorCodes.JOB_INVALID)).then(SlaValidation.verify(job.getSla(), StandardErrorCodes.JOB_INVALID)).then(
                ReactiveSecurityContextHolder.getContext())
                        .map(SecurityContext::getAuthentication)
                        .flatMap(a -> Mono.deferContextual(context ->
                                this.instanceTypeManagerInputPort.findInstanceTypes(tenant).collectMap(e -> e.getId())
                                        .map(instanceTypes -> checkInstanceTypes(job, instanceTypes))
                                        .flatMap(instanceTypes -> this.quotaManagerInputPort.canUpdateQuota(tenant, Quotas.JOBS_MAX, 1)
                                                .flatMap(b -> {
                                                    if (b.getT1()) {
                                                        Instant now = this.instantFactory.now();
                                                        job.setUpdated(now);
                                                        job.setCreated(now);
                                                        if (job.getOptions() == null) {
                                                            throw StandardErrorCodes.MISSING_PARAMETER.wrapAsException("options");
                                                        }

                                                        // Assigned in advance under `Idempotency-Key` (IdempotentCreationManager), random otherwise.
                                                        job.setId(IdempotentCreation.idFrom(context));
                                                        job.setProjectId(project.getId());
                                                        SasGitPasswords.seal(this.secretStore, tenant, job.getId(), job);

                                                        InternalAuthentication authentication = (InternalAuthentication) a;
                                                        if (AuthenticationType.USER.equals(authentication.getType())) {
                                                            // It is the JOB's owner that is set here, not the project's: the line
                                                            // wrote `project.setOwner(...)`, a copy-paste from
                                                            // `createProject` — the project is not even rewritten afterwards, so
                                                            // the assignment was lost AND the job went out with `owner: null`.
                                                            // Measured by workstream 15 (docs/handoff/J3-15.md §2): a job created
                                                            // by a user had no owner, and it is `owner`
                                                            // that the end-of-run notifications read
                                                            // (`EventManager#createJobNotification`).
                                                            job.setOwner(authentication.getUser().getId());
                                                        } else if (AuthenticationType.CLIENT.equals(authentication.getType())) {
                                                            Mono<Job> refused = checkClientOwner(authentication, job.getOwner());
                                                            if (refused != null) {
                                                                return refused;
                                                            }
                                                        }

                                                        Mono<Job> just = Mono.just(job);
                                                        for (JobEnricher jobEnricher : this.jobEnrichers) {
                                                            if (jobEnricher.isSupported(tenant)) {
                                                                just = just.flatMap(j -> jobEnricher.verifyAndPrepareForJob(tenant, j));
                                                            }
                                                        }

                                                        return just.flatMap(j -> prepareNotifications(tenant, job.getId(), null, job.getNotifications(), revealed).thenReturn(j))
                                                                .flatMap(j -> this.jobRepositoryAdapter.createJob(tenant, project, job))
                                                                .flatMap(j -> this.jobSchedulerAdapter.prepareJob(tenant, j))
                                                                .flatMap(j -> this.jobRepositoryAdapter.updateJob(tenant, j))
                                                                .flatMap(j -> planify(tenant, j))
                                                                .flatMap(p -> this.searchOperationAdapter.save(tenant, p).thenReturn(p))
                                                                .flatMap(p -> this.quotaManagerInputPort.incrementOrDecrementValueForQuota(tenant, Quotas.JOBS_MAX, 1).thenReturn(p))
                                                                .flatMap(r -> Mono.defer(() -> {
                                                                            if (AuthenticationType.USER.equals(authentication.getType())) {
                                                                                return this.activityRepositoryAdapter.createJob(tenant, authentication.getUser(), project, job)
                                                                                        .thenReturn(r);
                                                                            }
                                                                            return Mono.just(r);
                                                                        })
                                                                        .onErrorResume(e -> Mono.just(r)))
                                                                ;
                                                    }
                                                    return Mono.error(StandardErrorCodes.QUOTA_EXCEEDED.wrapAsException("jobs", b.getT2(), b.getT3(), b.getT4()));
                                                })
                                                .flatMap(p -> assignAfterCreation(tenant, (InternalAuthentication) a, job, p))
                                                .map(p -> graal.systems.system.domain.notifications.NotificationSecrets.reveal(p, p.getNotifications(), revealed))
                                        )));
    }

    /**
     * The assignments set when a job is created.
     * <ol>
     *   <li>{@code job-owner} to its creator (the current user, or the owner declared by
     *       an Application);</li>
     *   <li><strong>{@code Job Reader} to the job identity</strong> ({@code identity_id}), whoever
     *       the creator. When each run starts, the {@code pull-secrets-and-files} init-container
     *       calls the API back UNDER THIS IDENTITY ({@code GET /jobs/{id}/runs/{id}/files/unseal.properties}),
     *       and {@code getFile} requires {@code /job/read} on the job. Without this permission, measured on
     *       2026-09-30:
     *       a job created by agent-mcp ({@code create_job}) launched runs that received 400, and the
     *       seed had to set this role by hand for the demonstration job.</li>
     * </ol>
     */
    Mono<Job> assignAfterCreation(Tenant tenant, InternalAuthentication authentication, Job job, Job created) {
        Mono<Void> owner;
        if (AuthenticationType.USER.equals(authentication.getType())) {
            log.debug("Assign for current user {}/{}", authentication.getUser().getId(), authentication.getUser().getFirstname() + " " + authentication.getUser().getLastname());
            owner = this.rbacService.assignForCurrentUser(tenant, CommonRoles.JOB_OWNER, CommonActions.JOB, created.getId()).then();
        } else {
            log.debug("Assign for owner {}", job.getOwner());
            owner = this.rbacService.assign(
                    tenant,
                    CommonRoles.JOB_OWNER,
                    authentication.getType().toString().toLowerCase(Locale.ROOT),
                    job.getOwner(),
                    CommonActions.JOB,
                    created.getId()
            ).then();
        }
        String identityId = created.getIdentityId() != null ? created.getIdentityId() : job.getIdentityId();
        if (identityId == null) {
            return owner.thenReturn(created);
        }
        return owner
                .then(this.rbacService.assign(tenant, CommonRoles.JOB_READER, "client", identityId, CommonActions.JOB, created.getId()).then())
                .thenReturn(created);
    }

    /**
     * A notebook job (ADR 0042 §4): an uploaded notebook ({@code notebook}, relative path under
     * {@code /workspace}) OR inline ({@code source}, nbformat 4 JSON, at most
     * {@value graal.systems.system.NotebookOptions#MAX_SOURCE_BYTES} bytes), never both.
     */
    static void checkNotebook(graal.systems.system.NotebookOptions notebook) {
        boolean path = notebook.getNotebook() != null && !notebook.getNotebook().isBlank();
        boolean inline = notebook.getSource() != null && !notebook.getSource().isBlank();
        if (path == inline) {
            throw StandardErrorCodes.JOB_INVALID.wrapAsException("a notebook job needs exactly one of 'notebook' (a path in its libraries) or 'source' (the .ipynb itself)");
        }
        if (path) {
            String p = notebook.getNotebook().trim();
            if (p.startsWith("/") || p.contains("\\") || java.util.Arrays.stream(p.split("/")).anyMatch(s -> s.equals("..") || s.equals("."))
                    || !p.endsWith(".ipynb")) {
                throw StandardErrorCodes.JOB_INVALID.wrapAsException("'notebook' must be a relative path to a .ipynb file");
            }
        }
        if (inline) {
            if (notebook.getSource().getBytes(java.nio.charset.StandardCharsets.UTF_8).length > graal.systems.system.NotebookOptions.MAX_SOURCE_BYTES) {
                throw StandardErrorCodes.JOB_INVALID.wrapAsException("an inline notebook is limited to %d bytes: deposit it as a library".formatted(graal.systems.system.NotebookOptions.MAX_SOURCE_BYTES));
            }
            try {
                tools.jackson.databind.JsonNode tree = tools.jackson.databind.json.JsonMapper.builder().build().readTree(notebook.getSource());
                if (!tree.path("cells").isArray() || tree.path("nbformat").asInt(0) != 4) {
                    throw StandardErrorCodes.JOB_INVALID.wrapAsException("'source' must be a nbformat 4 notebook (cells, nbformat: 4)");
                }
            } catch (tools.jackson.core.JacksonException e) {
                throw StandardErrorCodes.JOB_INVALID.wrapAsException("'source' is not valid JSON");
            }
        }
        if (notebook.getKernel() != null && !notebook.getKernel().matches("[A-Za-z0-9._-]{1,64}")) {
            throw StandardErrorCodes.JOB_INVALID.wrapAsException("invalid kernel name");
        }
        if (notebook.getCellTimeoutSeconds() != null && (notebook.getCellTimeoutSeconds() < 1 || notebook.getCellTimeoutSeconds() > 86_400)) {
            throw StandardErrorCodes.JOB_INVALID.wrapAsException("cell_timeout_seconds must be between 1 and 86400");
        }
        if (notebook.getExperiment() != null && (notebook.getExperiment().isBlank() || notebook.getExperiment().length() > 256)) {
            throw StandardErrorCodes.JOB_INVALID.wrapAsException("invalid experiment name");
        }
        if (notebook.getParameters() != null) {
            for (String name : notebook.getParameters().keySet()) {
                if (name == null || !name.matches("[A-Za-z_][A-Za-z0-9_]{0,63}")) {
                    throw StandardErrorCodes.JOB_INVALID.wrapAsException("parameter names must be Python identifiers");
                }
            }
        }
    }

    private Map<String, InstanceType> checkInstanceTypes(Job job, Map<String, InstanceType> instanceTypes) {
        // Without options, the next line hit a NullPointerException: an anonymous 500 for an
        // incomplete body (measured on 2026-10-01, POST /projects/{id}/jobs without options).
        if (job.getOptions() == null) {
            throw StandardErrorCodes.MISSING_PARAMETER.wrapAsException("options");
        }
        if (job.getOptions() instanceof SqlOptions) {
            // F3.3 (lot L05): a SQL job has no pod, its instance type is optional.
            checkOptionalInstanceType(instanceTypes, job.getOptions().getInstanceType());
        } else {
            checkInstanceType(instanceTypes, job.getOptions().getInstanceType(), "instanceType");
        }
        if (job.getOptions() instanceof SparkOptions) {
            // Spark LOCAL (D1, 2026-09-29): a single pod, sized by instanceType; DISTRIBUTED from
            // numberExecutors >= 2 (ADR 0047, SparkClusterSpec). driverInstanceType is accepted and ignored.
        } else if (job.getOptions() instanceof FlinkOptions) {
            // Flink (ADR 0044): LOCAL (a single pod, instanceType) without number_task_managers; beyond that,
            // a STANDALONE cluster of the run (FlinkClusterSpec), whose instance types are checked.
            if (job.getOptions().isGpu()) {
                throw StandardErrorCodes.INVALID_DEFINITION.wrapAsException("GPU unavailable for the Flink runtime");
            }
            checkFlinkCluster(instanceTypes, job.getOptions());
        } else if (job.getOptions() instanceof PythonOptions) {
            if (job.getOptions().isGpu()) {
                throw StandardErrorCodes.INVALID_DEFINITION.wrapAsException("GPU unavailable for the Python runtime");
            }
        } else if (job.getOptions() instanceof graal.systems.system.NotebookOptions notebook) {
            if (job.getOptions().isGpu()) {
                throw StandardErrorCodes.INVALID_DEFINITION.wrapAsException("GPU unavailable for the notebook runtime");
            }
            checkNotebook(notebook);
        } else if (job.getOptions() instanceof DaskOptions) {
            // Dask LOCAL (D1, v1.1): a single pod, sized by instanceType (LocalRuntimeMode).
            // driverInstanceType, workerInstanceType and numberWorkers are accepted and ignored.
        } else if (DistributedTraining.isDistributed(job.getOptions())) {
            // ADR 0048: an indexed Job, all members at the workers' size (DistributedTraining).
            // The instance types of the roles are OPTIONAL (failing that: instanceType), but a
            // named type must exist; the number of members is bounded.
            try {
                DistributedTraining.of(job.getOptions());
            } catch (IllegalArgumentException e) {
                throw StandardErrorCodes.INVALID_DEFINITION.wrapAsException(e.getMessage());
            }
            if (job.getOptions() instanceof TensorflowOptions options) {
                checkOptionalInstanceType(instanceTypes, options.getReplicaInstanceType());
            } else if (job.getOptions() instanceof MxnetOptions options) {
                checkOptionalInstanceType(instanceTypes, options.getSchedulerInstanceType());
                checkOptionalInstanceType(instanceTypes, options.getServerInstanceType());
                checkOptionalInstanceType(instanceTypes, options.getWorkerInstanceType());
                if (job.getOptions().isGpu()) {
                    throw StandardErrorCodes.INVALID_DEFINITION.wrapAsException("GPU unavailable for the MXNET runtime");
                }
            } else if (job.getOptions() instanceof PytorchOptions options) {
                checkOptionalInstanceType(instanceTypes, options.getMasterInstanceType());
                checkOptionalInstanceType(instanceTypes, options.getWorkerInstanceType());
            } else if (job.getOptions() instanceof XgboostOptions options) {
                checkOptionalInstanceType(instanceTypes, options.getMasterInstanceType());
                checkOptionalInstanceType(instanceTypes, options.getWorkerInstanceType());
                // F4.3 (lot L05): XGBoost knows how to use a card (pytorch-gpu image, device=cuda).
            } else if (job.getOptions() instanceof RayOptions options) {
                // DISTRIBUTED Ray (number_workers >= 2): head + workers at the workers' size. No card: the
                // ray image is the CPU one (F4.3: no GPU node proven).
                checkOptionalInstanceType(instanceTypes, options.getDriverInstanceType());
                checkOptionalInstanceType(instanceTypes, options.getWorkerInstanceType());
                if (job.getOptions().isGpu()) {
                    throw StandardErrorCodes.INVALID_DEFINITION.wrapAsException("GPU unavailable for the Ray runtime");
                }
            }
        } else if (job.getOptions() instanceof DbtOptions options) {
            if (job.getOptions().isGpu()) {
                throw StandardErrorCodes.INVALID_DEFINITION.wrapAsException("GPU unavailable for the DBT runtime");
            }
            // D1, v1.1: a command outside the list is refused HERE (400), not in the pod; an adapter
            // missing from the image answers 501 feature_disabled (DbtCommands).
            try {
                DbtCommands.parse(options.getCommand());
            } catch (IllegalArgumentException e) {
                throw StandardErrorCodes.INVALID_DEFINITION.wrapAsException(e.getMessage());
            }
            DbtCommands.checkAdapter(options.getAdapter());
            graal.systems.system.DbtGit.check(options);
            if (options.getRepository() == null && StringUtils.isNotBlank(options.getProjectDir()) && !DbtCommands.isProjectDir(options.getProjectDir())) {
                throw StandardErrorCodes.INVALID_DEFINITION.wrapAsException(
                        "project_dir must be an absolute path in the image ([A-Za-z0-9._/-], no '..' segment)");
            }
        } else if (job.getOptions() instanceof RayOptions options) {
            if (job.getOptions().isGpu()) {
                throw StandardErrorCodes.INVALID_DEFINITION.wrapAsException("GPU unavailable for the Ray runtime");
            }
        } else if (job.getOptions() instanceof AirflowOptions) {
            if (job.getOptions().isGpu()) {
                throw StandardErrorCodes.INVALID_DEFINITION.wrapAsException("GPU unavailable for the Airflow runtime");
            }
        } else if (job.getOptions() instanceof SASOptions sas) {
            // L12 (ADR 0052): the program goes into the run's ConfigMap (1 MiB at most, keys and
            // metadata included); empty or too big, it is refused HERE (400), not in the pod.
            SasPrograms.check(sas);
            if (job.getOptions().isGpu()) {
                throw StandardErrorCodes.INVALID_DEFINITION.wrapAsException("GPU unavailable for the SAS runtime");
            }
        } else if (job.getOptions() instanceof graal.systems.system.DltOptions dlt) {
            // ADR 0110: repository, directory, entry point and parameters refused HERE (explicit 400), not in the pod.
            graal.systems.system.DltPrograms.check(dlt);
            if (job.getOptions().isGpu()) {
                throw StandardErrorCodes.INVALID_DEFINITION.wrapAsException("GPU unavailable for the dlt runtime");
            }
        } else if (job.getOptions() instanceof graal.systems.system.DbmateOptions dbmate) {
            // ADR 0118: repository, migrations folder, command, `after` script, target database: refused HERE (explicit 400).
            graal.systems.system.DbmatePrograms.check(dbmate, job.getSecrets() != null && !job.getSecrets().isEmpty());
            if (job.getOptions().isGpu()) {
                throw StandardErrorCodes.INVALID_DEFINITION.wrapAsException("GPU unavailable for the dbmate runtime");
            }
        } else {
            checkJvmFamily(instanceTypes, job.getOptions());
            if (job.getOptions() instanceof DockerOptions docker) {
                checkInitSteps(job.isContinuous(), docker);
            }
        }
        if (job.getOptions().isGpu()) {
            // F4.3 (lot L05): only TensorFlow, PyTorch and XGBoost have a GPU image; and the pod must
            // be of an instance type that carries cards (gpus >= 1), otherwise it would request nothing.
            if (!GpuScheduling.supportsGpu(job.getOptions())) {
                throw StandardErrorCodes.INVALID_DEFINITION.wrapAsException("GPU unavailable for the "
                        + job.getOptions().getClass().getSimpleName().replace("Options", "") + " runtime");
            }
            String podType = GpuScheduling.podInstanceType(job.getOptions());
            InstanceType pod = podType == null ? null : instanceTypes.get(podType);
            if (pod == null || pod.getGpus() < 1) {
                throw StandardErrorCodes.INVALID_DEFINITION.wrapAsException("instance type " + podType + " has no GPU, the job asks for one");
            }
        }
        return instanceTypes;
    }

    /**
     * Lot L04 (2026-10-10): the JVM, stream and Hadoop types of registry §0 ({@code spring-batch},
     * {@code spring-cloud-data-flow}, {@code akka-data-pipeline}, {@code beam}, {@code pulsar},
     * {@code apachehadoop}, {@code apachemapreduce}, {@code hive}, {@code apachesqoop}, {@code docker}).
     * Everything that would make the run fail in its pod is refused HERE, with an explicit 400.
     */
    /** The instance type of the Spark workers of a distributed hive or apachesqoop (ADR 0105, H7): known, if written. */
    static void checkExecutorInstanceType(Map<String, InstanceType> instanceTypes, String executorInstanceType) {
        if (StringUtils.isNotBlank(executorInstanceType) && instanceTypes != null && !instanceTypes.containsKey(executorInstanceType)) {
            throw StandardErrorCodes.INSTANCE_TYPE_NOT_FOUND.wrapAsException(executorInstanceType);
        }
    }

    /**
     * Distributed Sqoop (ADR 0105, H7): the workers do not have the bucket's S3 keys (they only go to the driver,
     * rule 9);
     * only an import into an Iceberg table ({@code --hive-import}, signing offloaded to the catalog facade) writes
     * there. Elsewhere: explicit 400, rather than a run that fails in the executors.
     */
    static void checkDistributedSqoop(SqoopOptions sqoop, java.util.List<String> words) {
        if (graal.systems.system.SparkClusterSpec.of(sqoop).isEmpty()) {
            return;
        }
        if (!"import".equals(words.get(0)) || words.stream().noneMatch("--hive-import"::equals)) {
            throw StandardErrorCodes.INVALID_DEFINITION.wrapAsException("number_executors: a distributed Sqoop run imports into an "
                    + "Iceberg table (import --hive-import); the Spark workers do not receive the keys of the bucket");
        }
    }

    static void checkJvmFamily(Map<String, InstanceType> instanceTypes, Options options) {
        if (!(options instanceof JvmOptions || options instanceof HiveOptions || options instanceof SqoopOptions
                || options instanceof DockerOptions)) {
            return;
        }
        if (options.isGpu()) {
            throw StandardErrorCodes.INVALID_DEFINITION.wrapAsException("GPU unavailable for the "
                    + options.getClass().getSimpleName().replace("Options", "") + " runtime");
        }
        if (options instanceof BeamOptions beam) {
            // Beam Python (§3.22, 2026-11-09): Python entry point, no jar; the Java fields are refused for it.
            checkBeamLanguage(beam);
        } else if (options instanceof JvmOptions jvm && jvm.getMainLibrary() == null) {
            throw StandardErrorCodes.MISSING_PARAMETER.wrapAsException("main_library");
        }
        if (options instanceof BeamOptions beam) {
            String runner = StringUtils.trimToEmpty(beam.getRunner()).toLowerCase(java.util.Locale.ROOT);
            if (!runner.isEmpty() && !BeamOptions.DIRECT.equals(runner) && !BeamOptions.FLINK.equals(runner)) {
                throw graal.systems.core.SharedErrorCodes.WRONG_TYPE_PARAMETER.wrapAsException(
                        "runner", "direct, flink", beam.getRunner());
            }
            checkFlinkCluster(instanceTypes, beam);
        } else if (options instanceof PulsarJobOptions pulsar) {
            try {
                PulsarJobOptions.normalizedTopics(pulsar.getTopics());
            } catch (IllegalArgumentException e) {
                throw StandardErrorCodes.INVALID_DEFINITION.wrapAsException(e.getMessage());
            }
        } else if (options instanceof HiveOptions hive) {
            if (hive.getLines() == null || hive.getLines().stream().allMatch(StringUtils::isBlank)) {
                throw StandardErrorCodes.MISSING_PARAMETER.wrapAsException("lines");
            }
            checkExecutorInstanceType(instanceTypes, hive.getExecutorInstanceType());
        } else if (options instanceof SqoopOptions sqoop) {
            java.util.List<String> words;
            try {
                words = SqoopCommand.parse(sqoop.getCommand());
            } catch (IllegalArgumentException e) {
                throw StandardErrorCodes.INVALID_DEFINITION.wrapAsException(e.getMessage());
            }
            checkDistributedSqoop(sqoop, words);
            checkExecutorInstanceType(instanceTypes, sqoop.getExecutorInstanceType());
            // Turnkey Sqoop (2026-10-19): the project connection provides --connect, --username and the
            // password; writing them too would be ambiguous (which one wins?). Without a connection, --connect is required.
            boolean connect = words.stream().anyMatch(w -> w.equals("--connect") || w.startsWith("--connect="));
            boolean username = words.stream().anyMatch(w -> w.equals("--username") || w.startsWith("--username="));
            if (StringUtils.isNotBlank(sqoop.getConnectionId())) {
                if (!sqoop.getConnectionId().strip().matches("[A-Za-z0-9-]{1,64}")) {
                    throw graal.systems.core.SharedErrorCodes.WRONG_TYPE_PARAMETER.wrapAsException(
                            "connection_id", "the identifier of a data connection of the project", sqoop.getConnectionId());
                }
                if (connect || username || StringUtils.isNotBlank(sqoop.getPasswordEnv())) {
                    throw StandardErrorCodes.INVALID_DEFINITION.wrapAsException("connection_id: the connection provides"
                            + " --connect, --username and the password; remove them from command and password_env");
                }
            } else if (!connect) {
                throw StandardErrorCodes.MISSING_PARAMETER.wrapAsException("connection_id (or --connect in command)");
            }
            if (StringUtils.isNotBlank(sqoop.getPasswordEnv()) && !sqoop.getPasswordEnv().matches("[A-Za-z_][A-Za-z0-9_]*")) {
                throw graal.systems.core.SharedErrorCodes.WRONG_TYPE_PARAMETER.wrapAsException(
                        "password_env", "a secret name of the job ([A-Za-z_][A-Za-z0-9_]*)", sqoop.getPasswordEnv());
            }
        } else if (options instanceof DockerOptions docker) {
            if (StringUtils.isBlank(docker.getImage()) && StringUtils.isBlank(docker.getDockerImage())) {
                throw StandardErrorCodes.MISSING_PARAMETER.wrapAsException("image");
            }
            // Rule 9 (backend/CLAUDE.md, ADR 0083): never a registry credential CARRIED BY THE JOB. A private
            // image is pulled with `<key>-pull`, created from the TENANT's registry secret (metadata
            // `registry-secret-id`, set by the administrator) if the tenant allowlist permits the image.
            if (StringUtils.isNotBlank(docker.getCredentials())) {
                throw StandardErrorCodes.INVALID_DEFINITION.wrapAsException("credentials: a docker job carries no"
                        + " registry credential; a private image is pulled with the tenant's registry secret"
                        + " (declared by the platform administrator) if the tenant's allowlist permits it");
            }
        }
    }

    /**
     * {@code init_steps} of a docker job (2026-10-26, {@link DockerInitStep}): at most {@value
     * DockerInitStep#MAX_STEPS},
     * each one named (short DNS, unique), with an image and a command. The images go through the allowlists
     * along with the job's ({@code checkDockerImage}). A CONTINUOUS docker job has no step: its Deployment
     * would restart the init-containers on every pod, and there is nothing "before" a service.
     */
    /**
     * The UID of the platform's two Kerberos containers ({@code kinit}, {@code krb5-renew} sidecar: {@code
     * platformUid}
     * of {@code templates/_kerberos.ftl}, ADR 0114 lot K1): a user step never takes it (security
     * counter-review of 2026-11-22, B-1).
     */
    static final int KERBEROS_PLATFORM_UID = 10002;

    static void checkInitSteps(boolean continuous, DockerOptions docker) {
        List<DockerInitStep> steps = docker.getInitSteps();
        if (steps == null || steps.isEmpty()) {
            return;
        }
        if (continuous) {
            throw StandardErrorCodes.INVALID_DEFINITION.wrapAsException("init_steps: reserved for a one-off docker job");
        }
        if (steps.size() > DockerInitStep.MAX_STEPS) {
            throw StandardErrorCodes.INVALID_DEFINITION.wrapAsException("init_steps: at most " + DockerInitStep.MAX_STEPS + " steps");
        }
        java.util.Set<String> names = new java.util.HashSet<>();
        for (DockerInitStep step : steps) {
            if (step == null || StringUtils.isBlank(step.getName()) || !DockerInitStep.NAME.matcher(step.getName()).matches()) {
                throw graal.systems.core.SharedErrorCodes.WRONG_TYPE_PARAMETER.wrapAsException(
                        "init_steps[].name", "a short DNS name ([a-z0-9-], at most 30 characters)", step == null ? null : step.getName());
            }
            if (!names.add(step.getName())) {
                throw StandardErrorCodes.INVALID_DEFINITION.wrapAsException("init_steps: duplicate name '" + step.getName() + "'");
            }
            if (StringUtils.isBlank(step.getImage())) {
                throw StandardErrorCodes.MISSING_PARAMETER.wrapAsException("init_steps[" + step.getName() + "].image");
            }
            if (StringUtils.isBlank(step.getCommand())) {
                throw StandardErrorCodes.MISSING_PARAMETER.wrapAsException("init_steps[" + step.getName() + "].command");
            }
            if (step.getRunAsUser() != null && (step.getRunAsUser() < 1 || step.getRunAsUser() > Integer.MAX_VALUE
                    || step.getRunAsUser() == KERBEROS_PLATFORM_UID)) {
                throw graal.systems.core.SharedErrorCodes.WRONG_TYPE_PARAMETER.wrapAsException(
                        "init_steps[" + step.getName() + "].run_as_user", "a non-root uid (1 to 2147483647), except "
                                + KERBEROS_PLATFORM_UID + " (reserved for the platform's Kerberos containers)", String.valueOf(step.getRunAsUser()));
            }
        }
    }

    /** A Python module: identifiers separated by dots ({@code pipelines.count}). */
    private static final java.util.regex.Pattern PYTHON_MODULE =
            java.util.regex.Pattern.compile("[A-Za-z_][A-Za-z0-9_]*(\\.[A-Za-z_][A-Za-z0-9_]*)*");

    /**
     * The language of a {@code beam} job (§3.22): {@code java} (default) requires {@code main_library} and refuses
     * {@code file}/{@code module}; {@code python} requires {@code file} OR {@code module} (not both) and
     * refuses the jar, the class and the {@code -D}s, which would not be read there. Any other language: 400.
     */
    static void checkBeamLanguage(BeamOptions beam) {
        String language = beam.normalizedLanguage();
        boolean file = StringUtils.isNotBlank(beam.getFile());
        boolean module = StringUtils.isNotBlank(beam.getModule());
        if (BeamOptions.JAVA.equals(language)) {
            if (file || module) {
                throw StandardErrorCodes.INVALID_DEFINITION.wrapAsException(
                        "file, module: reserved for a Python Beam pipeline (language: python)");
            }
            if (beam.getMainLibrary() == null) {
                throw StandardErrorCodes.MISSING_PARAMETER.wrapAsException("main_library");
            }
            return;
        }
        if (!BeamOptions.PYTHON.equals(language)) {
            throw graal.systems.core.SharedErrorCodes.WRONG_TYPE_PARAMETER.wrapAsException(
                    "language", "java, python", beam.getLanguage());
        }
        if (!file && !module) {
            throw StandardErrorCodes.MISSING_PARAMETER.wrapAsException("file (ou module)");
        }
        if (file && module) {
            throw StandardErrorCodes.INVALID_DEFINITION.wrapAsException(
                    "file, module: one or the other, not both");
        }
        if (module && !PYTHON_MODULE.matcher(beam.getModule().strip()).matches()) {
            throw graal.systems.core.SharedErrorCodes.WRONG_TYPE_PARAMETER.wrapAsException(
                    "module", "a Python module (identifiers separated by dots)", beam.getModule());
        }
        if (file && (beam.getFile().strip().startsWith("/") || java.util.Arrays.asList(beam.getFile().strip().split("/")).contains(".."))) {
            throw graal.systems.core.SharedErrorCodes.WRONG_TYPE_PARAMETER.wrapAsException(
                    "file", "a path relative to /workspace, without '..'", beam.getFile());
        }
        if (beam.getMainLibrary() != null || StringUtils.isNotBlank(beam.getMainClassName())
                || (beam.getProperties() != null && !beam.getProperties().isEmpty())) {
            throw StandardErrorCodes.INVALID_DEFINITION.wrapAsException("main_library, main_class_name, properties:"
                    + " reserved for a Java Beam pipeline; in Python, use file or module and the job's libraries");
        }
    }

    /** The run's standalone Flink cluster (flink, beam on FlinkRunner): number and instance types. */
    static void checkFlinkCluster(Map<String, InstanceType> instanceTypes, Options options) {
        java.util.Optional<FlinkClusterSpec> cluster;
        try {
            cluster = FlinkClusterSpec.of(options);
        } catch (IllegalArgumentException e) {
            throw StandardErrorCodes.INVALID_DEFINITION.wrapAsException(e.getMessage());
        }
        cluster.ifPresent(spec -> {
            if (spec.taskManagers() > FlinkClusterSpec.MAX_TASK_MANAGERS) {
                throw StandardErrorCodes.INVALID_DEFINITION.wrapAsException("number_task_managers: at most "
                        + FlinkClusterSpec.MAX_TASK_MANAGERS + " TaskManagers per run");
            }
            checkInstanceType(instanceTypes, spec.jobManagerInstanceType(), "jobManagerInstanceType");
            checkInstanceType(instanceTypes, spec.taskManagerInstanceType(), "taskManagerInstanceType");
            // A JobManager or a TaskManager under 1 GiB does not start (Flink's memory computation).
            for (String instanceType : List.of(spec.jobManagerInstanceType(), spec.taskManagerInstanceType())) {
                InstanceType instance = instanceTypes.get(instanceType);
                if (instance.getMemory() != null && instance.getMemory().toMegabytes() < 1024) {
                    throw StandardErrorCodes.INVALID_DEFINITION.wrapAsException("Flink cluster: instance " + instanceType
                            + " has less than 1 GiB, too little for a JobManager or a TaskManager");
                }
            }
        });
    }

    @Transactional
    @Override
    public Mono<Job> deleteJobByJobId(Tenant tenant, String jobId) {
        return this.internalFindJobById(tenant, jobId)
                .flatMap(j ->
                        this.rbacService.doIfAnyPermissions(tenant, List.of(
                                        Scope.of(CommonActions.JOB, j.getId(), CommonActions.JOB_DELETE),
                                        Scope.of(CommonActions.PROJECT, j.getProjectId(), CommonActions.JOB_DELETE)
                                ),
                                internalDelete(tenant, j)
                        ));
    }

    /** Writes (or removes) the job's due time: a job that is no longer scheduled by cron has none anymore. */
    private Mono<Job> planify(Tenant tenant, Job job) {
        return JobPlanning.plan(tenant.getId(), job, this.instantFactory.now())
                .map(planned -> this.jobScheduleRepositoryAdapter.save(planned))
                .orElseGet(() -> this.jobScheduleRepositoryAdapter.delete(tenant.getId(), job.getId()))
                .thenReturn(job);
    }

    private Mono<Job> internalDelete(Tenant tenant, Job j) {
        return this.projectRepositoryAdapter.findProjectById(tenant, j.getProjectId())
                .flatMap(project ->
                        cleanAgentRunsForJob(tenant, j)
                                // Where its runs ran: the cleanup now only targets these infrastructures and devices,
                                // each one bounded (an unreachable target held up the deletion ~15 min, 2026-11-24).
                                .then(this.jobRepositoryAdapter.findRunTargetsByJobId(tenant, j).collectList())
                                .flatMap(runs -> this.jobSchedulerAdapter.cleanForJob(tenant, j, runs))
                                .then(this.jobRepositoryAdapter.deleteRunForJob(tenant, j))
                                .then(Mono.defer(() -> this.runRetentionManagerInputPort.forgetJob(tenant, j.getId())))
                                .then(this.jobRepositoryAdapter.deleteJob(tenant, j))
                                .then(Mono.defer(() -> this.rbacService.forgetResource(tenant, CommonActions.JOB, j.getId())))
                                .then(this.jobScheduleRepositoryAdapter.delete(tenant.getId(), j.getId()))
                                .then(this.searchOperationAdapter.delete(tenant, j))
                                .then(Mono.defer(() -> this.notificationSecrets == null ? Mono.<Void>empty()
                                        : this.notificationSecrets.forgetAll(tenant, graal.systems.system.domain.notifications.NotificationSecrets.JOB, j.getId())))
                                .then(this.quotaManagerInputPort.incrementOrDecrementValueForQuota(tenant, Quotas.JOBS_MAX, -1))
                                .thenReturn(j)
                                .flatMap(r -> ReactiveSecurityContextHolder.getContext()
                                        .map(SecurityContext::getAuthentication)
                                        .flatMap(a -> {
                                            InternalAuthentication authentication = (InternalAuthentication) a;
                                            if (AuthenticationType.USER.equals(authentication.getType())) {
                                                return this.activityRepositoryAdapter.deleteJob(tenant, authentication.getUser(), project, j)
                                                        .thenReturn(r);
                                            }
                                            return Mono.just(r);
                                        })
                                        .onErrorResume(e -> Mono.just(r))))
                ;
    }

    @Override
    public Mono<JobRun> updateRun(Tenant tenant, String jobId, String runId) {
        return this.findJobByJobId(tenant, jobId)
                .flatMap(j -> this.jobRepositoryAdapter.findRunByJobIdAndRunId(tenant, jobId, runId)
                        .flatMap(r -> this.jobSchedulerAdapter.cleanForRun(tenant, j, r)
                                .thenReturn(r)
                        )
                );
    }

    @Transactional
    @Override
    public Mono<JobRun> deleteRunByJobIdAndRunId(Tenant tenant, String jobId, String runId) {
        // 2026-12-11 (security review): deleting a run was only protected by the READ permission on the job (a Project
        // Reader deleted a run in progress and killed its pods). /job/edit or /run/delete on the job, or
        // /run/delete on its project, is required.
        return this.findJobByJobId(tenant, jobId)
                .flatMap(j -> this.rbacService.doIfAnyPermissions(tenant, j.getProjectId() == null
                                ? List.of(Scope.of(CommonActions.JOB, j.getId(), CommonActions.JOB_EDIT),
                                        Scope.of(CommonActions.JOB, j.getId(), CommonActions.RUN_DELETE))
                                : List.of(Scope.of(CommonActions.JOB, j.getId(), CommonActions.JOB_EDIT),
                                        Scope.of(CommonActions.JOB, j.getId(), CommonActions.RUN_DELETE),
                                        Scope.of(CommonActions.PROJECT, j.getProjectId(), CommonActions.RUN_DELETE)),
                        Mono.just(j)))
                .flatMap(j -> this.jobRepositoryAdapter.findRunByJobIdAndRunId(tenant, jobId, runId)
                        .flatMap(r -> cleanForDeletedRun(tenant, j, r, withoutStopFailure(r, Mono.defer(() -> this.jobSchedulerAdapter.cleanForRun(tenant, j, r))))
                                .then(this.jobRepositoryAdapter.deleteRunForJob(tenant, j, r))
                                .then(Mono.defer(() -> this.runRetentionManagerInputPort.forgetRun(tenant, r.getId())))
                                .then(this.runLogArchiver == null ? Mono.<Void>empty() : this.runLogArchiver.delete(tenant, j, r))
                                .thenReturn(r)
                        )
                );
    }

    @Override
    public Flux<String> getFiles(Tenant tenant, String jobId, String runId) {
        return this.findJobByJobId(tenant, jobId)
                .flatMapMany(j -> this.jobRepositoryAdapter.findRunByJobIdAndRunId(tenant, jobId, runId)
                        .flatMapMany(r -> this.jobSchedulerAdapter.getFiles(tenant, j, r)));
    }

    @Override
    public Mono<Pair<String, byte[]>> getFile(Tenant tenant, String jobId, String runId, String filename) {
        return this.findJobByJobId(tenant, jobId)
                .flatMap(j -> checkSecretsFile(j, filename).then(this.jobRepositoryAdapter.findRunByJobIdAndRunId(tenant, jobId, runId))
                        .flatMap(r -> this.jobSchedulerAdapter.getFile(tenant, j, r, filename)));
    }

    /**
     * SEC-10: the value of a secret is never read back. A run receives the values of its job's secrets because its init
     * container asks for them UNDER THE IDENTITY OF THE JOB; nobody else gets them, whatever they may read.
     */
    private Mono<Void> checkSecretsFile(Job job, String filename) {
        if (!JobSchedulerAdapter.SECRETS_FILE.equals(filename)) {
            return Mono.empty();
        }
        return this.rbacService.callerIdentity()
                .filter(caller -> "client".equals(caller.type()) && StringUtils.isNotBlank(caller.id()) && caller.id().equals(job.getIdentityId()))
                .switchIfEmpty(Mono.error(() -> StandardErrorCodes.RUN_SECRETS_RESERVED.wrapAsException(job.getId())))
                .then();
    }
}
