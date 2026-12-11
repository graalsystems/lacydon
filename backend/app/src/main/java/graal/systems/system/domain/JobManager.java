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
     * Les secrets de signature des webhooks d'alerte (2026-10-19) ; absent dans les tests unitaires qui
     * construisent le gestionnaire à la main (le {@code secret} venu du client est effacé quand même).
     */
    @Setter
    @Autowired(required = false)
    @Lazy
    private graal.systems.system.domain.notifications.NotificationSecrets notificationSecrets;

    /** Avant l'écriture : ids et secrets des webhooks ; {@code revealed} reçoit ceux à rendre une fois. */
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

    /** R0.5 : registres d'où un {@code docker_image} explicite peut venir ({@link ImageRegistryAllowlist}). */
    @Setter
    @Value("${" + ImageRegistryAllowlist.PROPERTY + ":" + ImageRegistryAllowlist.DEFAULT + "}")
    private String allowedRegistries = ImageRegistryAllowlist.DEFAULT;

    /**
     * Lot L1 (ADR 0083) : préfixe du projet Harbor public des images de runtime, seul à se tirer sans
     * identifiant ni allowlist de locataire ({@link TenantImages}).
     */
    @Setter
    @Value("${" + TenantImages.PUBLIC_PROPERTY + ":" + TenantImages.PUBLIC_DEFAULT + "}")
    private String publicImagePrefix = TenantImages.PUBLIC_DEFAULT;

    /**
     * Le suivi des runs ({@code RunEventWatcher}) est-il actif ? Alors un statut TERMINAL lu sur le Job Kubernetes d'un run
     * encore {@code unknown} n'est pas rendu tel quel ({@link #remoteStatus}).
     */
    @Setter
    @Value("${graal.run.watcher.enabled:true}")
    private boolean runWatcherEnabled = true;

    /** Lot L1 (ADR 0083 §2) : Cilium présent, donc l'egress FQDN des connexions {@code http} possible (501 sinon). */
    @Setter
    @Value("${graal.run.network-policy.cilium:false}")
    private boolean ciliumFqdn;

    /** Lot L1 : les connexions du projet qu'un job cite par {@code options.connections}. Par champ : constructeur figé par les tests. */
    @Setter
    @org.springframework.context.annotation.Lazy
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private graal.systems.system.port.DataConnectionManagerInputPort dataConnections;

    /**
     * Revue securite du 2026-09-29 : un jeton CLIENT nomme {@code owner}, et le role
     * {@code job-owner} est pose sur {@code ("client", owner)}. Sans controle, un client designait
     * n'importe quel autre principal comme proprietaire — il lui donnait des droits, ou prenait son
     * nom dans les notifications. {@code owner} doit donc etre l'appelant lui-meme ({@code azp},
     * a defaut {@code sub}) : absent → 400 {@code MISSING_OWNER}, autre → 400 {@code INVALID_OWNER}.
     *
     * @return {@code null} si le proprietaire est l'appelant, sinon l'erreur a rendre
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

    /** 400 {@code IMAGE_REGISTRY_NOT_ALLOWED} si le {@code docker_image} du job vient d'ailleurs. */
    /**
     * Revue de sécurité du 2026-10-02 (bloquant) : {@code identity_id} était libre à la création et au
     * PATCH d'un job. Avec {@code /job/edit}, on y posait l'identité d'une AUTRE application du
     * locataire (l'agent MCP, l'identité d'un autre projet), et le lancement remettait au pod ce que
     * CETTE identité peut lire (clés S3 de ses buckets, secrets). Poser une identité exige désormais
     * {@code /identity/use} sur elle (rôle « Identity User », ou {@code /identity/*} du locataire) —
     * ou d'être cette identité. Refus : 400 {@code IDENTITY_NOT_USABLE}, le même que l'identité existe
     * ou non (pas d'oracle).
     */
    Mono<Void> checkIdentityUse(Tenant tenant, String identityId) {
        return IdentityUse.check(this.rbacService, tenant, identityId);
    }

    /**
     * Les secrets d'un run sont tirés par {@code pull-secrets-and-files} SOUS l'identité du job, et ce
     * conteneur n'est rendu que si elle existe (identité facultative, {@code findOptionalIdentity}). Un job
     * avec {@code secrets} sans {@code identity_id} finissait donc {@code complete} avec ses variables VIDES,
     * sans rien dire (mesuré sur dev le 2026-10-28, preuve du coffre HashiCorp Vault). Refus nommé, 400.
     */
    /**
     * kafka-mirror (ADR 0105, H10) : l'auteur du job lit la source et écrit dans la cible, avec SES droits — le run,
     * lui, relit les deux flux sous l'identité de la plateforme. Sans ce contrôle, un job répliquerait un flux d'un
     * autre projet que son auteur ne lit pas.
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
     * Lot L1 (ADR 0083) : l'allowlist d'images PAR LOCATAIRE (400 {@code IMAGE_NOT_ALLOWED_FOR_TENANT}) et les
     * connexions citées par le job (400 {@code RUN_CONNECTION_INVALID}, 501 {@code feature_disabled}
     * {@code run-egress/fqdn} sans Cilium), en plus de l'allowlist globale. Au lancement, l'adaptateur
     * refait les mêmes contrôles : l'écriture n'est pas la seule porte.
     */
    Mono<Void> checkDockerImage(Tenant tenant, Job job) {
        return checkImage(tenant, job).then(checkConnections(tenant, job));
    }

    /** Les seules images (allowlists globale et du locataire) : aucune connexion lue. */
    private Mono<Void> checkImage(Tenant tenant, Job job) {
        return checkDockerImage(job)
                .then(Mono.fromRunnable(() -> TenantImages.check(job, tenant, this.publicImagePrefix)));
    }

    private Mono<Void> checkConnections(Tenant tenant, Job job) {
        // Différé : un job hadoop-assess ou hdfs-copy reçoit ses connexions d'une étape précédente de la chaîne.
        return Mono.defer(() -> checkConnectionsNow(tenant, job));
    }

    private Mono<Void> checkConnectionsNow(Tenant tenant, Job job) {
        // ADR 0109 : une connexion LIÉE est aussi citée (elle ouvre la sortie réseau du run).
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
     * ADR 0109 : les connexions LIÉES au job ({@code options.connection_bindings}). Forme (au plus 16, rôle, préfixe
     * valide, unique, non réservé, non imbriqué), puis chaque connexion : du MÊME projet que le job (une connexion d'un
     * autre projet ou d'un autre locataire n'existe pas ici), LISIBLE par l'appelant ({@code /project/read}, la règle de
     * lecture des connexions), d'un type que le run sait recevoir, et dont aucune variable n'est déjà posée par
     * {@code options.env}. Tout refus : 400 {@code JOB_INVALID} qui nomme la liaison. Rien n'est ouvert ici : les secrets
     * se décident au lancement, sous l'IDENTITÉ du job.
     */
    Mono<Void> checkConnectionBindings(Tenant tenant, Job job) {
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
            return Flux.range(0, bindings.size())
                    .concatMap(i -> {
                        graal.systems.system.ConnectionBinding b = bindings.get(i);
                        return this.dataConnections.findConnectionById(tenant, project, b.getConnectionId())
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

    Mono<Void> checkDockerImage(Job job) {
        // Un job de construction d'image de runtime (ADR 0097) n'est créé que par RuntimeManager, qui pose
        // RuntimeBuilds.InternalLaunch dans le contexte Reactor ; par POST/PATCH /jobs : 400 JOB_INVALID.
        // (Dette 53, 2026-10-03 : c'était 501, le chemin kaniko étant coupé.)
        if (job != null && job.getOptions() instanceof RuntimeOptions) {
            return refuseOutsideRuntimeBuilds();
        }
        return Mono.fromRunnable(() -> ImageRegistryAllowlist.checkJob(job, ImageRegistryAllowlist.parse(this.allowedRegistries)));
    }

    /** 501 {@value HadoopOptions#FEATURE} pour un job {@code hadoop} brut (type coupé le 2026-11-03), vide sinon. */
    static Mono<Void> refuseHadoopJobType(Job job) {
        return job != null && job.getOptions() instanceof HadoopOptions
                ? Mono.error(() -> new FeatureDisabledException(HadoopOptions.FEATURE)) : Mono.empty();
    }

    /**
     * Le job du test des connexions ({@link graal.systems.system.ConnectionTestRuns}) : sous
     * {@link graal.systems.system.ConnectionTestRuns.Launch} (posé par {@code ConnectionTestRunManager}, aucun client
     * HTTP ne peut le poser), il est REMPLACÉ en mémoire par sa forme canonique — le job stocké ne fournit que son
     * identité, la seule connexion citée est celle du test ; sans ce marqueur, 400 {@code JOB_INVALID}. Un autre job
     * sous ce marqueur est refusé de même. Les autres passent tels quels.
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
            // Type d'instance et échéance : ceux du gestionnaire (réglages), jamais ceux du job stocké, qu'un PATCH change.
            return Mono.just(graal.systems.system.ConnectionTestRuns.canonicalJob(job, launch.get().connection().getId(),
                    launch.get().instanceType(), launch.get().timeoutSeconds()));
        });
    }

    /** Vide sous {@link graal.systems.system.RuntimeBuilds.InternalLaunch}, 400 {@code JOB_INVALID} sinon. */
    static Mono<Void> refuseOutsideRuntimeBuilds() {
        return Mono.deferContextual(ctx -> ctx.hasKey(graal.systems.system.RuntimeBuilds.InternalLaunch.class)
                ? Mono.<Void>empty()
                : Mono.error(StandardErrorCodes.JOB_INVALID.wrapAsException(graal.systems.system.RuntimeBuilds.NOT_A_PUBLIC_JOB)));
    }

    /** Fige la définition low-code du job dans les métadonnées du run (champ existant du contrat). */
    /** Les métadonnées d'un run que seul {@link #freezeLowCodeDefinition} écrit. */
    static final List<String> FROZEN_LOWCODE_KEYS = LowCodeCredentials.RUN_KEYS;

    /**
     * Revue de contrôle du 2026-09-30, point 3 : {@code PATCH /jobs/{job}/runs/{run}} réécrivait les
     * métadonnées du run, donc la définition figée ET son empreinte, que l'init-container fait traduire.
     * Les quatre clés {@code lowcode_*} sont recopiées depuis le run stocké : un PATCH ne les change
     * ni ne les retire, et ne peut pas en ajouter à un run qui n'en a pas.
     */
    static void keepFrozenLowCodeDefinition(JobRun oldJobRun, JobRun newJobRun) {
        if (newJobRun.getMetadata() == null) {
            newJobRun.setMetadata(new Metadata());
        }
        // ADR 0097 : la spécification d'une construction d'image (runtime_build) est figée de même.
        List<String> keys = new java.util.ArrayList<>(FROZEN_LOWCODE_KEYS);
        keys.add(graal.systems.system.RuntimeBuilds.RUN_METADATA);
        // ADR 0071, addendum : le marqueur et le résultat d'un test de connexion ne se posent ni ne se changent par PATCH.
        keys.add(graal.systems.system.ConnectionTestRuns.RUN_MARKER);
        keys.add(graal.systems.system.ConnectionTestRuns.RUN_RESULT);
        keys.add(graal.systems.system.ConnectionTestRuns.RUN_LOCK);
        // #1048 : la raison nommée de l'échec d'un run est écrite par le serveur seul.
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
     * 400 {@code LOWCODE_LITERAL_CREDENTIALS} si la définition low-code porte une clé S3 littérale
     * (fix/lowcode-definition, 2026-09-29) : elle serait stockée en clair dans les options du job.
     * Refusée à la création, à la mise à jour et au lancement d'un run (jobs écrits avant).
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
    /** Les échéances des jobs planifiés, lues par le planificateur interne (R2.3, ADR 0018). */
    private final JobScheduleRepositoryAdapter jobScheduleRepositoryAdapter;
    /** Journaux et rapports conservés des runs : partent avec le job ou le run (lots L3 et L4). */
    private final graal.systems.system.port.RunRetentionManagerInputPort runRetentionManagerInputPort;

    @Override
    public Mono<JobRun> updateRun(Tenant tenant, Job job, JobRun oldJobRun, JobRun newJobRun) {
        return this.rbacService.doIfAnyPermissions(tenant, List.of(
                Scope.of(CommonActions.JOB, job.getId(), CommonActions.JOB_EDIT),
                Scope.of(CommonActions.PROJECT, job.getProjectId(), CommonActions.JOB_DELETE)
        ), UserLabels.verify(newJobRun.getMetadata(), StandardErrorCodes.JOB_INVALID)
                .then(Mono.defer(() -> internalUpdateRun(tenant, job, oldJobRun, newJobRun))));
    }

    static final String KILLED = "killed";
    /** Statuts d'un run fini : le tuer ne les réécrit pas (un run « complete » le reste). */
    static final java.util.Set<String> TERMINAL = graal.systems.system.RunStatuses.TERMINAL;

    static String statusAfterKill(String before) {
        return before != null && TERMINAL.contains(before.toLowerCase(java.util.Locale.ROOT)) ? before : KILLED;
    }

    /** Archive des journaux (paresseuse : elle passe par le scheduler, qui dépend de ce gestionnaire) ; absente des tests qui le construisent à la main. */
    private RunLogArchiver runLogArchiver;

    @Autowired(required = false)
    void setRunLogArchiver(@org.springframework.context.annotation.Lazy RunLogArchiver runLogArchiver) {
        this.runLogArchiver = runLogArchiver;
    }

    /** Délai laissé à l'archive du journal d'un run annulé : au-delà, le ménage passe. */
    static final java.time.Duration KILL_ARCHIVE_TIMEOUT = java.time.Duration.ofSeconds(10);

    private Mono<Void> archiveBeforeKill(Tenant tenant, Job job, JobRun run) {
        if (this.runLogArchiver == null) {
            return Mono.empty();
        }
        return this.runLogArchiver.archive(tenant, job, run)
                .timeout(KILL_ARCHIVE_TIMEOUT, Mono.fromRunnable(() -> log.warn("Run {} annulé : archive du journal abandonnée au bout de {}", run.getId(), KILL_ARCHIVE_TIMEOUT)));
    }

    private Mono<JobRun> internalUpdateRun(Tenant tenant, Job job, JobRun oldJobRun, JobRun newJobRun) {
        keepFrozenLowCodeDefinition(oldJobRun, newJobRun);
        Mono<JobRun> res = Mono.just(newJobRun);
        boolean killing = !oldJobRun.getStatus().equals(newJobRun.getStatus()) && KILLED.equals(newJobRun.getStatus());
        if (killing) {
            // Le statut ne vient d'ici qu'une fois le ménage fait. Avant (mesuré sur dev le 2026-10-02) :
            // l'ancien statut était remis « pour que le watcher décide » — mais le Job supprimé n'émet
            // plus aucun événement de fin, le run restait « running » pour toujours.
            String before = oldJobRun.getStatus();
            newJobRun.setStatus(before);
            // Le journal d'abord : le ménage supprime les pods, et avec eux tout ce que Kubernetes en gardait.
            res = archiveBeforeKill(tenant, job, oldJobRun)
                    .then(cleanForKilledRun(tenant, job, newJobRun))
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
                // Un run tué n'émet plus d'événement de fin (son Job est supprimé) : sa fin se compte ici,
                // et seulement s'il n'était pas déjà fini (statusAfterKill garde alors l'ancien statut).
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

    /** L'usage des runs (facturation) ; absent des tests qui construisent ce gestionnaire à la main. */
    private UsageRepositoryAdapter usageRepositoryAdapter;

    @Autowired(required = false)
    void setUsageRepositoryAdapter(UsageRepositoryAdapter usageRepositoryAdapter) {
        this.usageRepositoryAdapter = usageRepositoryAdapter;
    }

    /** ADR 0105, lot H7 : les conteneurs YARN réservés par un run, facturés à son annulation aussi. */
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
     * La fin d'un run ANNULÉ (2026-10-26, facturation à l'usage) : il n'émet plus d'événement de fin (son
     * Job est supprimé), donc rien n'écrivait son usage — un run tué au bout de trois heures ne coûtait
     * rien. Il est marqué fini par la MÊME écriture conditionnelle que les événements
     * ({@code transitionRun}, {@code finished_at}) : seul le gagnant facture, deux arrêts concurrents (PATCH
     * et arrêt du workflow) ou une fin arrivée entre-temps n'écrivent pas deux fois. Durée facturée :
     * démarrage effectif ({@code started_at}, lu en base AVANT l'arrêt) → annulation ; jamais démarré = 0.
     * Un échec est journalisé : l'arrêt, lui, a eu lieu.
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
                        log.info("Run {}/{} annulé : aucun usage d'instance (démarrage {})", job.getId(), oldJobRun.getId(),
                                oldJobRun.getStartedAt() == null ? "inconnu" : oldJobRun.getStartedAt());
                        return Mono.<Void>empty();
                    }
                    return this.usageRepositoryAdapter.createUsages(tenant, usages).then();
                    });
                })
                .onErrorResume(e -> {
                    log.error("Run {}/{} annulé : usage d'instance non écrit", job.getId(), oldJobRun.getId(), e);
                    return Mono.empty();
                });
    }

    /**
     * Le ménage d'un run tué. Sur un device en mode agent (ADR 0085), il n'y a pas d'apiserver à
     * joindre : une commande {@code cancel} (ou l'état désiré sans ce service) part vers le device ;
     * ailleurs, l'ordonnanceur Kubernetes supprime ses objets.
     */
    private Mono<Void> cleanForKilledRun(Tenant tenant, Job job, JobRun run) {
        return cleanOnTarget(tenant, job, run, Mono.defer(() -> this.jobSchedulerAdapter.cleanForRun(tenant, job, run)));
    }

    /**
     * Le ménage d'un run qu'on supprime (le run seul, ou tout son job) : un run encore vivant sur un
     * device agent — un service surtout — est retiré du device ; sans cela, il y tourne sans fin
     * (preuve e2e du 2026-10-19). Un run terminé n'y a plus rien.
     */
    private Mono<Void> cleanForDeletedRun(Tenant tenant, Job job, JobRun run, Mono<Void> otherwise) {
        if (graal.systems.system.RunStatuses.isTerminal(run.getStatus())) {
            return otherwise;
        }
        return cleanOnTarget(tenant, job, run, otherwise);
    }

    /** Les runs vivants d'un job qu'on supprime, retirés de leurs devices agents ; le reste passe par {@code cleanForJob}. */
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
                            log.warn("Run {} tué sur le device agent {} : aucun composant edge, aucune commande cancel envoyée",
                                    run.getId(), run.getDeviceId());
                            return Mono.<Void>empty();
                        }
                        return this.edgeRunDispatcher.cancel(tenant, device.get(), job, run);
                    }
                    return otherwise;
                });
    }

    /**
     * Le chemin d'exécution des devices en mode agent (ADR 0085). Par CHAMP et facultatif, comme
     * {@code sqlJobRunner} : les tests de ce gestionnaire le construisent avec ses arguments positionnels.
     */
    @Setter
    @Autowired(required = false)
    @org.springframework.context.annotation.Lazy
    private graal.systems.system.adapter.EdgeRunDispatcherAdapter edgeRunDispatcher;

    /**
     * ADR 0101 : STS armé ET {@code allow-untrusted} — une infrastructure non fiable reçoit les bibliothèques et le
     * staging hadoop par des identifiants temporaires bornés ; ce ne sont plus des « clés du locataire » à retenir.
     * Par setter et facultatif (pas par champ : {@code ModularityTest}) : absent pour les tests qui construisent ce
     * gestionnaire à la main.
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
        // Le refus était CONSTRUIT puis jeté (`Mono.error(...)` en instruction, sans `return`) : un PATCH
        // changeait le type en silence, et des options absentes sortaient en NPE, donc 500 (2026-10-03,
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
                        // ADR 0109 : les connexions (liées, puis citées) ne sont lues qu'APRÈS le droit d'éditer le job
                        // (revue du 2026-11-05) : un lecteur n'apprend rien d'une connexion par un PATCH refusé.
                        checkConnectionBindings(tenant, newJob).then(checkConnections(tenant, newJob))
                                .then(UserLabels.verify(newJob.getMetadata(), StandardErrorCodes.JOB_INVALID)).then(SlaValidation.verify(newJob.getSla(), StandardErrorCodes.JOB_INVALID))
                                .then(ScheduleTarget.check(this.rbacService, tenant, oldJob.getSchedule(), newJob.getSchedule(), StandardErrorCodes.JOB_INVALID))
                                // Le type `ai` n'a jamais été implémenté : 501, après le droit (2026-10-19).
                                .then(graal.systems.system.domain.notifications.NotificationSecrets.refuseUnsupported(newJob.getNotifications())).then(Mono.zip(
                                        Mono.just(newJob),
                                        this.projectManagerInputPort.findProjectById(tenant, oldJob.getProjectId())
                                ))
                                                    // TODO check that the type is not changed
                                .map(t2 -> {
                                    t2.getT1().setUpdated(this.instantFactory.now());
                                    SasGitPasswords.seal(this.secretStore, tenant, oldJob.getId(), t2.getT1());
                                    return t2;
                                })
                                .flatMap(t2 -> prepareNotifications(tenant, oldJob.getId(), oldJob.getNotifications(), t2.getT1().getNotifications(), revealed).thenReturn(t2))
                                .flatMap(t2 -> this.jobRepositoryAdapter.updateJob(tenant, t2.getT1()).thenReturn(t2))
                                // Un PATCH du `schedule` (outil MCP `schedule_job`) est pris en compte ICI :
                                // l'échéance est recalculée depuis maintenant, ou retirée si le job n'est
                                // plus planifié. Avant R2.3, il était persisté puis ignoré.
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
                                // Les secrets créés ne sont posés que sur la RÉPONSE, après toute écriture.
                                .map(j -> graal.systems.system.domain.notifications.NotificationSecrets.reveal(j, j.getNotifications(), revealed))
                ));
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
        return this.jobRepositoryAdapter.findJobsWithUserScope(tenant, type)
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
     * Les métriques du cycle de vie des runs ({@code graal.runs.launched}, et {@code graal.runs.finished}
     * pour un arrêt). Par setter et facultatif, comme {@link #deviceApiserverPolicy} : les tests de ce
     * gestionnaire le construisent avec ses arguments positionnels, et n'enregistrent alors rien.
     */
    private RunMetrics runMetrics = new RunMetrics(null);

    @Autowired(required = false)
    public void setMeterRegistry(MeterRegistry meterRegistry) {
        this.runMetrics = new RunMetrics(meterRegistry);
    }

    /** Le span {@code graal.trace.run.launch} ; facultatif (tests construits à la main : aucun span). */
    private ObservationRegistry observationRegistry = ObservationRegistry.NOOP;

    @Autowired(required = false)
    public void setObservationRegistry(ObservationRegistry observationRegistry) {
        this.observationRegistry = observationRegistry;
    }

    /**
     * Un lancement de run, compté UNE fois par appel dans {@code graal.runs.launched} : {@code scheduled}
     * (parti vers l'ordonnanceur), {@code rejected} (refus nommé : paramètre, droit, quota, fonction
     * coupée, job introuvable), {@code error} (le reste). Le type est celui du job, une fois lu.
     */
    @Transactional
    @Override
    public Mono<JobRun> createRunForJob(Tenant tenant, String jobId, JobRun jobRun) {
        AtomicReference<String> type = new AtomicReference<>(GraalMeter.UNKNOWN);
        // Span du lancement : type en attribut faible cardinalité ; locataire, job et run en attributs
        // du span seulement. Le TRACEPARENT posé dans le pod du run (RunTelemetry) est celui d'un span
        // enfant de celui-ci.
        return GraalObservations.observe(this.observationRegistry, GraalObservations.RUN_LAUNCH, "run launch",
                KeyValues.empty(),
                KeyValues.of(GraalObservations.kv(GraalObservations.TENANT_ID, tenant == null ? null : tenant.getId()),
                        GraalObservations.kv(GraalObservations.JOB_ID, jobId)),
                (observation, run) -> observation.highCardinalityKeyValue(GraalObservations.kv(GraalObservations.RUN_ID, run.getId())),
                observation -> observation.lowCardinalityKeyValue(GraalObservations.kv("graal.run.type", type.get())),
                () -> this.runMetrics.countLaunch(type::get, launchRun(tenant, jobId, jobRun, type)));
    }

    private Mono<JobRun> launchRun(Tenant tenant, String jobId, JobRun jobRun, AtomicReference<String> launchedType) {
        // La référence externe est bornée AVANT toute écriture (l'API la contrôle déjà : ce garde-fou couvre les autres appelants).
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
            // Un 500 `UNKNOWN` avec la vraie raison uniquement dans le journal : c'est le blocage n° 1
            // de l'acte 7 (l'outil MCP `run_job` ne pouvait pas deviner qu'il manquait un paramètre —
            // docs/handoff/J3-15.md §2). `MISSING_PARAMETER` rend un 400 qui NOMME le champ, et
            // remplit `errors[].field` (ADR 0014 §1) pour que la console le pointe.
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
                                                            // ADR 0097 : le job de construction d'un runtime ne se lance que par
                                                            // PATCH /runtimes/{id}/builds (RuntimeManager), jamais par POST …/runs.
                                                            .flatMap(j -> j.getOptions() instanceof RuntimeOptions
                                                                    ? refuseOutsideRuntimeBuilds().thenReturn(j) : Mono.just(j))
                                                            // Type hadoop brut coupé (2026-11-03) : 501 avant la création du run.
                                                            .flatMap(j -> refuseHadoopJobType(j).thenReturn(j))
                                                            // ADR 0071, addendum du 2026-11-04 : le job du test des connexions ne
                                                            // part QUE du gestionnaire du test, sous sa forme canonique.
                                                            .flatMap(JobManager::connectionTestLaunch)
                                                            // Lot L07 (F2.4) : un APERÇU lance le job avec une définition
                                                            // réduite (ancêtres de l'étape + tâche `preview`), posée dans le
                                                            // contexte Reactor par createPreviewRun — en mémoire seulement,
                                                            // le job stocké ne change pas ; tout le reste (droits, quotas,
                                                            // secrets, egress, figement) est le chemin d'un run ordinaire.
                                                            .flatMap(j -> Mono.deferContextual(ctx -> {
                                                                ctx.<PreviewOverride>getOrEmpty(PreviewOverride.class).ifPresent(o -> {
                                                                    if (j.getOptions() instanceof LowCodeOptions lowCode) {
                                                                        lowCode.setDefinition(o.definition());
                                                                        lowCode.setMode(o.mode());
                                                                    }
                                                                });
                                                                return Mono.just(j);
                                                            }))
                                                            // ANY, pas ALL. Exiger `/run/create` sur le projet ET sur le job
                                                            // rendait le lancement impossible a tout le monde sauf a un
                                                            // Tenant Administrator : `Project Owner` porte `/run/*` sur son
                                                            // PROJET et rien sur un job qu'il n'a pas cree, `Job Owner` porte
                                                            // `/run/*` sur SON job et rien sur le projet. Aucun role du
                                                            // catalogue ne satisfait les deux. Mesure du 2026-09-26, compte
                                                            // `agent-mcp` du locataire energie-demo :
                                                            //   POST /jobs/{id}/runs -> 400 UNAUTHORIZED
                                                            //   « /run/create on project 30070f44…/run/create on job 76a8339c… »
                                                            // C'est le blocage des actes 4 (claire lance le job) et 7
                                                            // (l'agent le lance) — docs/handoff/J3-15.md §1ter, ou il etait
                                                            // attribue au catalogue de roles.
                                                            // Le message d'erreur lui-meme dit « at one of the following
                                                            // action » : la conjonction n'a jamais ete voulue.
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
     * Un appareil ne peut recevoir un run qu'une fois son cluster déclaré (ADR 0027) : enrôlé mais
     * sans {@code target.kubeconfig}, l'ordonnanceur tombait sur un {@code null} (500 anonyme). Un
     * appareil inconnu rend 400 {@code DEVICE_NOT_FOUND}, pas un {@code Mono} vide.
     */
    static Mono<Device> deviceReadyForRun(Mono<Device> device, String deviceId, DeviceApiserverPolicy policy) {
        return device
                .switchIfEmpty(Mono.error(() -> StandardErrorCodes.DEVICE_NOT_FOUND.wrapAsException(deviceId)))
                .flatMap(d -> {
                    if (graal.systems.system.DeviceModes.isAgent(d)) {
                        // ADR 0085 : un device agent n'a ni kubeconfig ni apiserver ; ce qui peut partir
                        // vers lui est décidé par le chemin edge (EdgeRunDispatcherAdapter#refusal).
                        return Mono.just(d);
                    }
                    if (!(d.getTarget() instanceof KubernetesTarget target)) {
                        return Mono.error(StandardErrorCodes.DEVICE_NOT_READY.wrapAsException(deviceId));
                    }
                    // Revérifiée à CHAQUE run (revue du 2026-10-01, point 2) : la liste blanche a pu
                    // changer depuis l'écriture, et un nom d'hôte se résout de nouveau ici.
                    // Sans politique (contexte mal monté), AUCUN run ne part vers un device (revue N4).
                    Optional<String> refusal = policy == null
                            ? Optional.of("no device apiserver policy in this process: runs to devices are refused")
                            : policy.violation(target.getKubeconfig());
                    return refusal.<Mono<Device>>map(r -> Mono.error(StandardErrorCodes.INVALID_DEVICE_TARGET.wrapAsException(r)))
                            .orElseGet(() -> Mono.just(d));
                });
    }

    /**
     * Où un device peut envoyer graal-api (ADR 0027). Par CHAMP et facultatif : les tests de ce
     * gestionnaire le construisent avec ses arguments positionnels.
     */
    @Setter
    @Autowired(required = false)
    private DeviceApiserverPolicy deviceApiserverPolicy;

    /** Scelle le mot de passe git d'un job sas ({@link SasGitPasswords}) ; injecté par SETTER (pas de champ injecté : ModularityTest). */
    private graal.systems.core.adapter.TenantSecretStore secretStore;

    @Autowired(required = false)
    public void setSecretStore(graal.systems.core.adapter.TenantSecretStore secretStore) {
        this.secretStore = secretStore;
    }

    /**
     * Garde du moyen de paiement — S3, correctif obligatoire du plan ({@code docs/plan-relance.md}
     * §2 : « gate moyen de paiement desactive par config dans JobManager, vers la l.308 »).
     *
     * <p>Le legacy exigeait un moyen de paiement valide avant CHAQUE lancement de run, sans
     * aucun interrupteur : {@code findFavoriteOrRandomValidPaymentMethod} vide ⇒
     * {@code NO_VALID_PAYMENT_METHOD}. Le perimetre v1 supprime Stripe et la facturation ; le
     * seul adaptateur restant est un client Feign en boucle sur soi-meme. En l'etat, tout run
     * echouait — la garde n'etait pas « desactivee par config », elle etait <strong>armee sans
     * moyen de la desarmer</strong>, sur une fonction qui n'existe plus.</p>
     *
     * <p>Elle devient donc un drapeau explicite, <strong>a {@code false} par defaut</strong>,
     * comme le reste du tableau de {@code backend/FLAGS.md}. Le jour ou la facturation revient,
     * une ligne de configuration la rearme, et le code du controle n'a pas bouge.</p>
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

    /** Lot L07 (F2.4) : la définition et le mode d'un run d'APERÇU, en contexte Reactor. */
    public record PreviewOverride(tools.jackson.databind.JsonNode definition, String mode) {
    }

    @Override
    public Mono<JobRun> createPreviewRun(Tenant tenant, String jobId, JobRun jobRun, tools.jackson.databind.JsonNode definition, String mode) {
        return createRunForJob(tenant, jobId, jobRun)
                .contextWrite(ctx -> ctx.put(PreviewOverride.class, new PreviewOverride(definition, mode)));
    }

    /**
     * Le nom qu'on donne a un run que l'appelant n'a pas nomme : le nom du job, puis l'instant en
     * UTC a la seconde. Lisible dans la liste des executions, et suffisant pour distinguer deux
     * lancements du meme job — la colonne n'a aucune contrainte d'unicite.
     */
    static String defaultRunName(String lance, Instant now) {
        String base = StringUtils.isBlank(lance) ? "run" : lance.trim();
        return base + " " + now.truncatedTo(ChronoUnit.SECONDS).toString().replace("T", " ").replace("Z", "") + " UTC";
    }

    /**
     * Ce qu'un run peut emporter vers un DEVICE (ADR 0027, ADR 0025 « cluster externe », revue
     * sécurité du 2026-10-01 point 3). Le cluster d'un device est contrôlé par un membre du
     * locataire : le Secret du run y est lisible par lui.
     * <ul>
     *   <li>une bibliothèque fichier ou une source S3 low-code demanderait les clés RGW du LOCATAIRE
     *       (tous ses buckets, en écriture) : jamais vers un device, fiable ou non ;</li>
     *   <li>l'identité du job (son secret client) : seulement vers un device marqué {@code trusted}
     *       par l'administrateur de la plateforme.</li>
     * </ul>
     */
    static Optional<InternalException> deviceRunViolation(Device device, Job job) {
        return deviceRunViolation(device, job, null);
    }

    /** Avec le locataire : un job hadoop sur son datalake S3 emporte aussi ses clés (contre-revue du 2026-10-24, C). */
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
            // ADR 0085 : un device agent ne reçoit JAMAIS d'identité, de secret ni d'identifiants de
            // registre en v1, fiable ou non — refus nommé (DEVICE_IDENTITY_UNSUPPORTED), comme
            // deviceRunViolation refuse plutôt que d'omettre. Les bibliothèques fichier, elles, partent
            // DANS la commande signée : les clés S3 du locataire restent sur la plateforme.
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
            // Revue du 2026-10-24 (ADR 0025) : une infrastructure dont la cible a été écrite par un administrateur
            // de locataire vise un cluster qu'il contrôle — même règle qu'un device NON fiable, refus nommé.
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
                    // Le type choisi au lancement remplace celui du job pour CE run (lot L05, F4.2) :
                    // enrichisseurs (quota), ordonnanceur (limites du pod) et usage le voient tous.
                    RunInstanceType.applyTo(job, jobRun);
                    // Les garde-fous de calcul d'une politique d'agent (2026-12-05) : types, durée, simultanéité,
                    // dépense — AVANT toute écriture. L'échéance imposée ne vaut que pour CE run (job en mémoire).
                    return guardLaunch(tenant, job, jobRun)
                            .then(Mono.defer(() -> createCheckedRun(tenant, a, jobRun, withTargetAndMetadata, job, firewallRules)));
                });
    }

    /**
     * Le garde-fou de lancement posé par le pont des politiques d'agent (absent : rien). Un refus est une erreur nommée ;
     * sinon l'échéance qu'il impose, plus courte que celle du job, devient celle du run : l'ordonnanceur coupe le run à
     * cette échéance ({@code activeDeadlineSeconds}). Le job stocké ne change pas.
     */
    Mono<Void> guardLaunch(Tenant tenant, Job job, JobRun jobRun) {
        if (this.runLaunchGuard == null) {
            return Mono.empty();
        }
        return this.runLaunchGuard.check(tenant, job, jobRun)
                .doOnNext(job::setTimeoutSeconds)
                .then();
    }

    /** Le garde-fou de lancement (politiques d'agent) ; absent dans les tests qui construisent le gestionnaire à la main. */
    @Setter
    @Autowired(required = false)
    private graal.systems.system.adapter.RunLaunchGuardAdapter runLaunchGuard;

    private Mono<JobRun> createCheckedRun(Tenant tenant, Authentication a, JobRun jobRun, WithTargetAndMetadata withTargetAndMetadata, Job job, List<FirewallRule> firewallRules) {
        // L'identifiant d'un run lancé sous `Idempotency-Key` est attribué AVANT la création (IdempotentCreationManager) :
        // c'est ce qui permet à un rejeu de retrouver le run. Sans clé, un UUID tiré au hasard, comme toujours.
        return Mono.deferContextual(context -> createCheckedRun(tenant, a, jobRun, withTargetAndMetadata, job, firewallRules,
                IdempotentCreation.idFrom(context)));
    }

    private Mono<JobRun> createCheckedRun(Tenant tenant, Authentication a, JobRun jobRun, WithTargetAndMetadata withTargetAndMetadata, Job job, List<FirewallRule> firewallRules, String runId) {
        jobRun.setStatus("unknown");
        // #1048 : la raison d'un échec est écrite par le serveur à la fin du run, jamais posée au lancement.
        if (jobRun.getMetadata() != null) {
            jobRun.getMetadata().any().remove(graal.systems.system.RunFailures.RUN_METADATA);
        }

        jobRun.setId(runId);
        jobRun.setJobId(job.getId());
        jobRun.setProjectId(job.getProjectId());

        // `s_system.run.name` est NOT NULL en base et FACULTATIF au contrat. Sans nom, la requete
        // tombait sur `IllegalArgumentException: Value for parameter name must not be null` —
        // rendu au client en 500 `UNKNOWN` (meme famille que tenant.name / tenant.email, mesure
        // du 2026-09-26). Un nom de run se DEDUIT, donc on ne refuse pas l'appel : on le nomme,
        // comme la console l'affichera. Les clients qui en fabriquaient un (l'outil MCP
        // `run_job`) continuent d'imposer le leur.
        if (StringUtils.isBlank(jobRun.getName())) {
            // `created` vient d'etre pose par createRunForJob ; le repli couvre les autres appelants.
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
            // Un job écrit avant le correctif peut encore porter des clés : il ne part pas vers un pod.
            just = checkLowCodeCredentials(job).then(just);
            just = just.flatMap(t2 -> this.codeVerifierAdapter.verify(tenant, "etl", options.getMode(), options.getDefinition().toPrettyString()).thenReturn(t2));
        }

        return just
                // Revue du 2026-09-30, point 3 : la définition low-code est FIGÉE dans le run (empreinte,
                // identité, mode) ; l'init-container reçoit le code de CETTE version, pas de la
                // définition courante du job, que son auteur a pu changer depuis le lancement.
                .doOnNext(t3 -> freezeLowCodeDefinition(t3.getT2(), t3.getT3()))
                // Point 6 : on fige ET on lance le MÊME objet job (celui des enrichisseurs, t3.getT2()) :
                // les clés S3 sont résolues sur la définition qui est figée, pas sur une autre copie.
                .flatMap(t3 -> this.jobRepositoryAdapter.createRunForJob(tenant, t3.getT2(), t3.getT3())
                        .flatMap(res -> t3.getT2().getOptions() instanceof SqlOptions
                                // F3.3 (lot L05) : un job SQL ne passe pas par l'ordonnanceur Kubernetes.
                                ? sqlJobRunner().prepare(tenant, t3.getT2(), res)
                                // ADR 0085 : un device agent non plus — commande signée dans la boîte d'envoi.
                                : withTargetAndMetadata instanceof Device device && graal.systems.system.DeviceModes.isAgent(device)
                                ? edgeRunDispatcher().dispatch(tenant, device, t3.getT2(), res)
                                : this.jobSchedulerAdapter.run(tenant, t3.getT2(), res, firewallRules))
                        // TODO
                        .flatMap(res -> this.jobRepositoryAdapter.updateRun(tenant, job, res).map(r -> Tuples.of(job, r)))
                        // Le run est écrit (statut `running`) : l'exécution SQL peut commencer, ses
                        // événements ne seront plus écrasés par cette écriture.
                        .doOnNext(r -> {
                            if (t3.getT2().getOptions() instanceof SqlOptions) {
                                sqlJobRunner().start(tenant, t3.getT2(), r.getT2());
                            }
                        })
                        // ADR 0085 : de même, la commande edge ne part qu'une fois le statut `pending` écrit —
                        // un événement du device plus rapide que cette écriture serait écrasé par elle.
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
        // `findJobByJobId` rend un Mono VIDE pour un job inconnu, et un flatMapMany sur du vide rend
        // une liste vide : la route répondait donc `200 []` pour un identifiant qui n'existe pas —
        // « aucun run » et « aucun job » devenaient indistinguables (mesuré par le chantier 15,
        // docs/handoff/J3-15.md §2). Un agent qui sonde un run ne peut rien en conclure.
        return this.findJobByJobId(tenant, jobId)
                .switchIfEmpty(Mono.error(() -> StandardErrorCodes.JOB_NOT_FOUND.wrapAsException(jobId)))
                .flatMapMany(j -> this.jobRepositoryAdapter.findRunsByJobId(tenant, j).map(r -> Tuples.of(j, r)))
                .flatMap(fixMissingStatus(tenant));
    }

    /**
     * Le statut rendu pour un run encore {@code unknown} d'après son Job Kubernetes (lecture seule, rien n'est écrit).
     * Suivi des runs actif (2026-11-26) : un Job fini est rendu {@code running} — le run n'est {@code complete} ou
     * {@code failed} qu'une fois l'événement de fin écrit, avec ses résultats ({@code EventManager#statusOf}) ; un client
     * qui lisait les résultats au premier statut terminal les ratait. Suivi coupé ({@code graal.run.watcher.enabled=false}) :
     * ce sondage est la seule source du statut, rendu tel quel. Visible pour les tests.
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
                            // Un service sur un device (ADR 0085) n'a ni métadonnées ni infrastructure : pas d'URL
                            // publique, et surtout pas de NullPointerException (GET et PATCH du run en 500).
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
     * Le job SQL (F3.3, lot L05) : par CHAMP et facultatif, comme {@link #deviceApiserverPolicy} — les
     * tests de ce gestionnaire le construisent avec ses arguments positionnels.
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

    /** Un type d'instance facultatif : absent, rien ; nommé, il doit exister. */
    private static void checkOptionalInstanceType(Map<String, InstanceType> instanceTypes, String instanceType) {
        if (StringUtils.isNotBlank(instanceType) && !instanceTypes.containsKey(instanceType)) {
            throw StandardErrorCodes.INSTANCE_TYPE_NOT_FOUND.wrapAsException(instanceType);
        }
    }

    /**
     * Une bibliothèque {@code file} sans clé : 400 {@code MISSING_PARAMETER} qui nomme le champ, à l'écriture du job.
     * Avant (mesuré le 2026-10-29), le job s'enregistrait, et c'est son LANCEMENT qui sortait en 500 anonyme
     * (« Key cannot be empty », SDK S3) — le cas d'un client qui pose la clé rendue par un envoi échoué.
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
        // Le projet AVANT les contrôles : celui des connexions (options.connections) lit les connexions du
        // projet du job. Posé plus bas seulement, toute création qui citait une connexion sortait en 400
        // MISSING_PARAMETER project_id (mesuré le 2026-10-21, dev/smoke/client360.sh).
        job.setProjectId(project.getId());
        java.util.Map<String, String> revealed = new java.util.concurrent.ConcurrentHashMap<>();
        return refuseHadoopJobType(job).then(Mono.fromRunnable(() -> { HadoopAssess.normalize(job); HdfsCopy.normalize(job); IcebergMigration.normalize(job); Compare.normalize(job); KafkaMirror.normalize(job); })).then(checkMirrorStreams(tenant, job)).then(graal.systems.system.domain.notifications.NotificationSecrets.refuseUnsupported(job.getNotifications())).then(checkFileLibraryKeys(job)).then(checkSecretsNeedIdentity(job)).then(checkConnectionBindings(tenant, job)).then(checkDockerImage(tenant, job)).then(JobPlanning.checkCatchUp(job.getSchedule(), StandardErrorCodes.JOB_INVALID)).then(checkLowCodeCredentials(job)).then(checkSql(tenant, job)).then(checkIdentityUse(tenant, job.getIdentityId())).then(ScheduleTarget.check(this.rbacService, tenant, null, job.getSchedule(), StandardErrorCodes.JOB_INVALID)).then(UserLabels.verify(job.getMetadata(), StandardErrorCodes.JOB_INVALID)).then(SlaValidation.verify(job.getSla(), StandardErrorCodes.JOB_INVALID)).then(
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

                                                        // Attribué d'avance sous `Idempotency-Key` (IdempotentCreationManager), tiré au hasard sinon.
                                                        job.setId(IdempotentCreation.idFrom(context));
                                                        job.setProjectId(project.getId());
                                                        SasGitPasswords.seal(this.secretStore, tenant, job.getId(), job);

                                                        InternalAuthentication authentication = (InternalAuthentication) a;
                                                        if (AuthenticationType.USER.equals(authentication.getType())) {
                                                            // C'est l'owner du JOB qu'on pose ici, pas celui du projet : la ligne
                                                            // écrivait `project.setOwner(...)`, un copier-coller de
                                                            // `createProject` — le projet n'est même pas réécrit ensuite, donc
                                                            // l'affectation était perdue ET le job partait avec `owner: null`.
                                                            // Mesuré par le chantier 15 (docs/handoff/J3-15.md §2) : un job créé
                                                            // par un utilisateur n'avait pas de propriétaire, et c'est `owner`
                                                            // que lisent les notifications de fin de run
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
     * Les affectations posées à la création d'un job.
     * <ol>
     *   <li>{@code job-owner} à son créateur (l'utilisateur courant, ou le propriétaire déclaré par
     *       une Application) ;</li>
     *   <li><strong>{@code Job Reader} à l'identité du job</strong> ({@code identity_id}), quel que soit
     *       le créateur. Au démarrage de chaque run, l'init-container {@code pull-secrets-and-files}
     *       rappelle l'API SOUS CETTE IDENTITÉ ({@code GET /jobs/{id}/runs/{id}/files/unseal.properties}),
     *       et {@code getFile} exige {@code /job/read} sur le job. Sans ce droit, mesuré le 2026-09-30 :
     *       un job créé par agent-mcp ({@code create_job}) lançait des runs qui recevaient 400, et le
     *       seed devait poser ce rôle à la main pour le job de démonstration.</li>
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
     * Un job notebook (ADR 0042 §4) : un notebook déposé ({@code notebook}, chemin relatif sous
     * {@code /workspace}) OU inline ({@code source}, JSON nbformat 4, au plus
     * {@value graal.systems.system.NotebookOptions#MAX_SOURCE_BYTES} octets), jamais les deux.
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
        // Sans options, la ligne suivante tombait en NullPointerException : un 500 anonyme pour un
        // corps incomplet (mesuré le 2026-10-01, POST /projects/{id}/jobs sans options).
        if (job.getOptions() == null) {
            throw StandardErrorCodes.MISSING_PARAMETER.wrapAsException("options");
        }
        if (job.getOptions() instanceof SqlOptions) {
            // F3.3 (lot L05) : un job SQL n'a pas de pod, son type d'instance est facultatif.
            checkOptionalInstanceType(instanceTypes, job.getOptions().getInstanceType());
        } else {
            checkInstanceType(instanceTypes, job.getOptions().getInstanceType(), "instanceType");
        }
        if (job.getOptions() instanceof SparkOptions) {
            // Spark LOCAL (D1, 2026-09-29) : un seul pod, dimensionné par instanceType ; DISTRIBUÉ dès
            // numberExecutors >= 2 (ADR 0047, SparkClusterSpec). driverInstanceType est accepté et ignoré.
        } else if (job.getOptions() instanceof FlinkOptions) {
            // Flink (ADR 0044) : LOCAL (un seul pod, instanceType) sans number_task_managers ; au-delà,
            // un cluster STANDALONE du run (FlinkClusterSpec), dont les types d'instance sont vérifiés.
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
            // Dask LOCAL (D1, v1.1) : un seul pod, dimensionné par instanceType (LocalRuntimeMode).
            // driverInstanceType, workerInstanceType et numberWorkers sont acceptés et ignorés.
        } else if (DistributedTraining.isDistributed(job.getOptions())) {
            // ADR 0048 : un Job indexé, tous les membres à la taille des workers (DistributedTraining).
            // Les types d'instance des rôles sont FACULTATIFS (à défaut : instanceType), mais un type
            // nommé doit exister ; le nombre de membres est borné.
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
                // F4.3 (lot L05) : XGBoost sait se servir d'une carte (image pytorch-gpu, device=cuda).
            } else if (job.getOptions() instanceof RayOptions options) {
                // Ray RÉPARTI (number_workers >= 2) : tête + workers de la taille des workers. Pas de carte : l'image
                // ray est celle du CPU (F4.3 : aucun nœud GPU prouvé).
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
            // D1, v1.1 : une commande hors liste est refusée ICI (400), pas dans le pod ; un adaptateur
            // absent de l'image répond 501 feature_disabled (DbtCommands).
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
            // L12 (ADR 0052) : le programme part dans la ConfigMap du run (1 Mio au plus, clés et
            // métadonnées comprises) ; vide ou trop gros, il est refusé ICI (400), pas dans le pod.
            SasPrograms.check(sas);
            if (job.getOptions().isGpu()) {
                throw StandardErrorCodes.INVALID_DEFINITION.wrapAsException("GPU unavailable for the SAS runtime");
            }
        } else if (job.getOptions() instanceof graal.systems.system.DltOptions dlt) {
            // ADR 0110 : dépôt, répertoire, point d'entrée et paramètres refusés ICI (400 nommé), pas dans le pod.
            graal.systems.system.DltPrograms.check(dlt);
            if (job.getOptions().isGpu()) {
                throw StandardErrorCodes.INVALID_DEFINITION.wrapAsException("GPU unavailable for the dlt runtime");
            }
        } else if (job.getOptions() instanceof graal.systems.system.DbmateOptions dbmate) {
            // ADR 0118 : dépôt, dossier des migrations, commande, script `after` et base visée refusés ICI (400 nommé).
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
            // F4.3 (lot L05) : seuls TensorFlow, PyTorch et XGBoost ont une image GPU ; et le pod doit
            // être d'un type d'instance qui porte des cartes (gpus >= 1), sinon il ne demanderait rien.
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
     * Lot L04 (2026-10-10) : les types JVM, flux et Hadoop du registre §0 ({@code spring-batch},
     * {@code spring-cloud-data-flow}, {@code akka-data-pipeline}, {@code beam}, {@code pulsar},
     * {@code apachehadoop}, {@code apachemapreduce}, {@code hive}, {@code apachesqoop}, {@code docker}).
     * Tout ce qui ferait échouer le run dans son pod est refusé ICI, en 400 nommé.
     */
    /** Le type d'instance des workers Spark d'un hive ou d'un apachesqoop distribué (ADR 0105, H7) : connu, s'il est écrit. */
    static void checkExecutorInstanceType(Map<String, InstanceType> instanceTypes, String executorInstanceType) {
        if (StringUtils.isNotBlank(executorInstanceType) && instanceTypes != null && !instanceTypes.containsKey(executorInstanceType)) {
            throw StandardErrorCodes.INSTANCE_TYPE_NOT_FOUND.wrapAsException(executorInstanceType);
        }
    }

    /**
     * Sqoop distribué (ADR 0105, H7) : les workers n'ont pas les clés S3 du bucket (elles ne vont qu'au driver, règle 9) ;
     * seul un import vers une table Iceberg ({@code --hive-import}, signature déportée par la façade du catalogue) y
     * écrit. Ailleurs : 400 nommé, plutôt qu'un run qui échoue chez les exécuteurs.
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
            // Beam Python (§3.22, 2026-11-09) : point d'entrée Python, pas de jar ; les champs Java y sont refusés.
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
            // Sqoop clé en main (2026-10-19) : la connexion du projet fournit --connect, --username et le mot de
            // passe ; les écrire aussi serait ambigu (lequel gagne ?). Sans connexion, --connect est requis.
            boolean connect = words.stream().anyMatch(w -> w.equals("--connect") || w.startsWith("--connect="));
            boolean username = words.stream().anyMatch(w -> w.equals("--username") || w.startsWith("--username="));
            if (StringUtils.isNotBlank(sqoop.getConnectionId())) {
                if (!sqoop.getConnectionId().strip().matches("[A-Za-z0-9-]{1,64}")) {
                    throw graal.systems.core.SharedErrorCodes.WRONG_TYPE_PARAMETER.wrapAsException(
                            "connection_id", "l'identifiant d'une connexion de données du projet", sqoop.getConnectionId());
                }
                if (connect || username || StringUtils.isNotBlank(sqoop.getPasswordEnv())) {
                    throw StandardErrorCodes.INVALID_DEFINITION.wrapAsException("connection_id : la connexion fournit"
                            + " --connect, --username et le mot de passe ; les retirer de command et de password_env");
                }
            } else if (!connect) {
                throw StandardErrorCodes.MISSING_PARAMETER.wrapAsException("connection_id (ou --connect dans command)");
            }
            if (StringUtils.isNotBlank(sqoop.getPasswordEnv()) && !sqoop.getPasswordEnv().matches("[A-Za-z_][A-Za-z0-9_]*")) {
                throw graal.systems.core.SharedErrorCodes.WRONG_TYPE_PARAMETER.wrapAsException(
                        "password_env", "un nom de secret du job ([A-Za-z_][A-Za-z0-9_]*)", sqoop.getPasswordEnv());
            }
        } else if (options instanceof DockerOptions docker) {
            if (StringUtils.isBlank(docker.getImage()) && StringUtils.isBlank(docker.getDockerImage())) {
                throw StandardErrorCodes.MISSING_PARAMETER.wrapAsException("image");
            }
            // Règle 9 (backend/CLAUDE.md, ADR 0083) : jamais d'identifiant de registre PORTÉ PAR LE JOB. Une image
            // privée se tire avec `<clé>-pull`, créé depuis le secret de registre du LOCATAIRE (métadonnée
            // `registry-secret-id`, posée par l'administrateur) si l'allowlist du locataire autorise l'image.
            if (StringUtils.isNotBlank(docker.getCredentials())) {
                throw StandardErrorCodes.INVALID_DEFINITION.wrapAsException("credentials : un job docker ne porte aucun"
                        + " identifiant de registre ; une image privée se tire avec le secret de registre du locataire"
                        + " (déclaré par l'administrateur de la plateforme) si l'allowlist du locataire l'autorise");
            }
        }
    }

    /**
     * {@code init_steps} d'un job docker (2026-10-26, {@link DockerInitStep}) : au plus {@value DockerInitStep#MAX_STEPS},
     * chacune nommée (DNS court, unique), avec une image et une commande. Les images passent par les allowlists
     * avec celle du job ({@code checkDockerImage}). Un job docker CONTINU n'a pas d'étape : son Deployment
     * redémarrerait les init-containers à chaque pod, et il n'y a rien « avant » un service.
     */
    /**
     * L'UID des deux conteneurs Kerberos de la plateforme ({@code kinit}, sidecar {@code krb5-renew} : {@code platformUid}
     * de {@code templates/_kerberos.ftl}, ADR 0114 lot K1) : une étape d'utilisateur ne le prend jamais (contre-revue
     * sécurité du 2026-11-22, B-1).
     */
    static final int KERBEROS_PLATFORM_UID = 10002;

    static void checkInitSteps(boolean continuous, DockerOptions docker) {
        List<DockerInitStep> steps = docker.getInitSteps();
        if (steps == null || steps.isEmpty()) {
            return;
        }
        if (continuous) {
            throw StandardErrorCodes.INVALID_DEFINITION.wrapAsException("init_steps : réservées à un job docker ponctuel");
        }
        if (steps.size() > DockerInitStep.MAX_STEPS) {
            throw StandardErrorCodes.INVALID_DEFINITION.wrapAsException("init_steps : au plus " + DockerInitStep.MAX_STEPS + " étapes");
        }
        java.util.Set<String> names = new java.util.HashSet<>();
        for (DockerInitStep step : steps) {
            if (step == null || StringUtils.isBlank(step.getName()) || !DockerInitStep.NAME.matcher(step.getName()).matches()) {
                throw graal.systems.core.SharedErrorCodes.WRONG_TYPE_PARAMETER.wrapAsException(
                        "init_steps[].name", "un nom DNS court ([a-z0-9-], 30 caractères au plus)", step == null ? null : step.getName());
            }
            if (!names.add(step.getName())) {
                throw StandardErrorCodes.INVALID_DEFINITION.wrapAsException("init_steps : nom en double « " + step.getName() + " »");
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
                        "init_steps[" + step.getName() + "].run_as_user", "un uid non root (1 à 2147483647), sauf "
                                + KERBEROS_PLATFORM_UID + " (réservé aux conteneurs Kerberos de la plateforme)", String.valueOf(step.getRunAsUser()));
            }
        }
    }

    /** Un module Python : des identifiants séparés par des points ({@code pipelines.comptage}). */
    private static final java.util.regex.Pattern PYTHON_MODULE =
            java.util.regex.Pattern.compile("[A-Za-z_][A-Za-z0-9_]*(\\.[A-Za-z_][A-Za-z0-9_]*)*");

    /**
     * Le langage d'un job {@code beam} (§3.22) : {@code java} (défaut) exige {@code main_library} et refuse
     * {@code file}/{@code module} ; {@code python} exige {@code file} OU {@code module} (pas les deux) et
     * refuse le jar, la classe et les {@code -D}, qui n'y seraient pas lus. Tout autre langage : 400.
     */
    static void checkBeamLanguage(BeamOptions beam) {
        String language = beam.normalizedLanguage();
        boolean file = StringUtils.isNotBlank(beam.getFile());
        boolean module = StringUtils.isNotBlank(beam.getModule());
        if (BeamOptions.JAVA.equals(language)) {
            if (file || module) {
                throw StandardErrorCodes.INVALID_DEFINITION.wrapAsException(
                        "file, module : réservés à un pipeline Beam Python (language: python)");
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
                    "file, module : l'un ou l'autre, pas les deux");
        }
        if (module && !PYTHON_MODULE.matcher(beam.getModule().strip()).matches()) {
            throw graal.systems.core.SharedErrorCodes.WRONG_TYPE_PARAMETER.wrapAsException(
                    "module", "un module Python (identifiants séparés par des points)", beam.getModule());
        }
        if (file && (beam.getFile().strip().startsWith("/") || java.util.Arrays.asList(beam.getFile().strip().split("/")).contains(".."))) {
            throw graal.systems.core.SharedErrorCodes.WRONG_TYPE_PARAMETER.wrapAsException(
                    "file", "un chemin relatif à /workspace, sans « .. »", beam.getFile());
        }
        if (beam.getMainLibrary() != null || StringUtils.isNotBlank(beam.getMainClassName())
                || (beam.getProperties() != null && !beam.getProperties().isEmpty())) {
            throw StandardErrorCodes.INVALID_DEFINITION.wrapAsException("main_library, main_class_name, properties :"
                    + " réservés à un pipeline Beam Java ; en Python, file ou module et les bibliothèques du job");
        }
    }

    /** Le cluster Flink standalone du run (flink, beam sur FlinkRunner) : nombre et types d'instance. */
    static void checkFlinkCluster(Map<String, InstanceType> instanceTypes, Options options) {
        java.util.Optional<FlinkClusterSpec> cluster;
        try {
            cluster = FlinkClusterSpec.of(options);
        } catch (IllegalArgumentException e) {
            throw StandardErrorCodes.INVALID_DEFINITION.wrapAsException(e.getMessage());
        }
        cluster.ifPresent(spec -> {
            if (spec.taskManagers() > FlinkClusterSpec.MAX_TASK_MANAGERS) {
                throw StandardErrorCodes.INVALID_DEFINITION.wrapAsException("number_task_managers : au plus "
                        + FlinkClusterSpec.MAX_TASK_MANAGERS + " TaskManagers par run");
            }
            checkInstanceType(instanceTypes, spec.jobManagerInstanceType(), "jobManagerInstanceType");
            checkInstanceType(instanceTypes, spec.taskManagerInstanceType(), "taskManagerInstanceType");
            // Un JobManager ou un TaskManager sous 1 Gio ne démarre pas (calcul de la mémoire de Flink).
            for (String instanceType : List.of(spec.jobManagerInstanceType(), spec.taskManagerInstanceType())) {
                InstanceType instance = instanceTypes.get(instanceType);
                if (instance.getMemory() != null && instance.getMemory().toMegabytes() < 1024) {
                    throw StandardErrorCodes.INVALID_DEFINITION.wrapAsException("cluster Flink : l'instance " + instanceType
                            + " a moins de 1 Gio, trop peu pour un JobManager ou un TaskManager");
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

    /** Écrit (ou retire) l'échéance du job : un job qui n'est plus planifié par cron n'en a plus. */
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
                                // Où ses runs ont tourné : le ménage ne vise plus que ces infrastructures et devices,
                                // chacune bornée (une cible injoignable tenait la suppression ~15 min, 2026-11-24).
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
        // 2026-12-11 (revue sécurité) : la suppression d'un run n'était protégée que par la LECTURE du job (un Project
        // Reader supprimait un run en cours et tuait ses pods). Il faut /job/edit ou /run/delete sur le job, ou
        // /run/delete sur son projet.
        return this.findJobByJobId(tenant, jobId)
                .flatMap(j -> this.rbacService.doIfAnyPermissions(tenant, j.getProjectId() == null
                                ? List.of(Scope.of(CommonActions.JOB, j.getId(), CommonActions.JOB_EDIT),
                                        Scope.of(CommonActions.JOB, j.getId(), CommonActions.RUN_DELETE))
                                : List.of(Scope.of(CommonActions.JOB, j.getId(), CommonActions.JOB_EDIT),
                                        Scope.of(CommonActions.JOB, j.getId(), CommonActions.RUN_DELETE),
                                        Scope.of(CommonActions.PROJECT, j.getProjectId(), CommonActions.RUN_DELETE)),
                        Mono.just(j)))
                .flatMap(j -> this.jobRepositoryAdapter.findRunByJobIdAndRunId(tenant, jobId, runId)
                        .flatMap(r -> cleanForDeletedRun(tenant, j, r, Mono.defer(() -> this.jobSchedulerAdapter.cleanForRun(tenant, j, r)))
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
                .flatMap(j -> this.jobRepositoryAdapter.findRunByJobIdAndRunId(tenant, jobId, runId)
                        .flatMap(r -> this.jobSchedulerAdapter.getFile(tenant, j, r, filename)));
    }
}
