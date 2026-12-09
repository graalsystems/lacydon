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

import graal.systems.core.AuthenticationType;
import graal.systems.core.FeatureDisabledException;
import graal.systems.core.InternalAuthentication;
import graal.systems.core.Metadata;
import graal.systems.core.Tenant;
import graal.systems.core.date.InstantFactory;
import graal.systems.security.rbac.AbstractRbacService;
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.RbacService;
import graal.systems.system.Dependency;
import graal.systems.system.Job;
import graal.systems.system.JobRun;
import graal.systems.system.Runtime;
import graal.systems.system.RuntimeBuilds;
import graal.systems.system.RuntimeOptions;
import graal.systems.system.RuntimeVersion;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.adapter.RuntimeImageAdapter;
import graal.systems.system.adapter.RuntimeMetadataRepositoryAdapter;
import graal.systems.system.adapter.RuntimeRegistryAdapter;
import graal.systems.system.port.JobManagerInputPort;
import graal.systems.system.port.ProjectManagerInputPort;
import graal.systems.system.port.RuntimeBuildResultsPort;
import graal.systems.system.port.RuntimeManagerInputPort;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Les runtimes : le CATALOGUE de la plateforme (global, écrit par l'administrateur de la plateforme) et, depuis
 * l'ADR 0097 (2026-10-27), les runtimes CONSTRUITS PAR UN LOCATAIRE (une base de la plateforme + des paquets pip),
 * vus de lui seul.
 */
@Slf4j
@Service
public class RuntimeManager implements RuntimeManagerInputPort, RuntimeBuildResultsPort {

    /** Le nom logique de l'outil de construction dans la table des images ({@code RuntimeImageResolver.IMAGE_BUILDER}). */
    static final String IMAGE_BUILDER = "image-builder";
    /** Le scope du job de construction : hors des listes de jobs d'un projet. */
    static final String BUILD_JOB_SCOPE = "system";

    private final RuntimeMetadataRepositoryAdapter runtimeMetadataRepositoryAdapter;
    private final RuntimeRegistryAdapter runtimeRegistryAdapter;
    private final JobManagerInputPort jobManagerInputPort;
    private final ProjectManagerInputPort projectManagerInputPort;
    private final RuntimeImageAdapter runtimeImageAdapter;
    private final InstantFactory instantFactory;
    private final RbacService rbacService;
    private final List<String> bases;
    private final String pipIndexUrl;
    private final String instanceType;
    private final long timeoutSeconds;

    @Autowired
    public RuntimeManager(RuntimeMetadataRepositoryAdapter runtimeMetadataRepositoryAdapter,
                          RuntimeRegistryAdapter runtimeRegistryAdapter,
                          JobManagerInputPort jobManagerInputPort,
                          ProjectManagerInputPort projectManagerInputPort,
                          RuntimeImageAdapter runtimeImageAdapter,
                          InstantFactory instantFactory,
                          RbacService rbacService,
                          @Value("${graal.runtime.build.bases:python}") String bases,
                          @Value("${graal.runtime.build.pip-index-url:}") String pipIndexUrl,
                          @Value("${graal.runtime.build.instance-type:Standard_General_G1_v1}") String instanceType,
                          @Value("${graal.runtime.build.timeout-seconds:1800}") long timeoutSeconds) {
        this.runtimeMetadataRepositoryAdapter = runtimeMetadataRepositoryAdapter;
        this.runtimeRegistryAdapter = runtimeRegistryAdapter;
        this.jobManagerInputPort = jobManagerInputPort;
        this.projectManagerInputPort = projectManagerInputPort;
        this.runtimeImageAdapter = runtimeImageAdapter;
        this.instantFactory = instantFactory;
        this.rbacService = rbacService;
        this.bases = bases == null ? List.of() : Arrays.stream(bases.split(",")).map(String::strip).filter(s -> !s.isEmpty()).toList();
        this.pipIndexUrl = pipIndexUrl == null ? "" : pipIndexUrl.strip();
        this.instanceType = instanceType;
        this.timeoutSeconds = timeoutSeconds;
    }

    @Override
    public Flux<Runtime> findRuntimes(Tenant tenant) {
        return this.runtimeMetadataRepositoryAdapter.findRuntimes(tenant);
    }

    @Override
    public Mono<Runtime> findRuntimeById(Tenant tenant, String id) {
        return this.runtimeMetadataRepositoryAdapter.findRuntimeById(tenant, id);
    }

    /**
     * Le catalogue des runtimes est GLOBAL (vu par tous les locataires) : l'écrire est un geste de
     * l'administrateur de la plateforme. Avant le 2026-10-03, tout jeton dont l'émetteur était le
     * realm `admin` passait — y compris une Application ou un client sans le rôle `platform-admin`.
     */
    private Mono<Boolean> isAdmin() {
        return this.rbacService.isPlatformAdministrator();
    }

    /** Un runtime du LOCATAIRE s'écrit et se construit par son administrateur (403 {@code UNAUTHORIZED} sinon). */
    private <T> Mono<T> asTenantAdmin(Tenant tenant, Mono<T> work) {
        return this.rbacService.doIfPermission(tenant, CommonActions.TENANT, tenant.getId(), CommonActions.TENANT_ADMIN, work);
    }

    /**
     * 501 {@value RuntimeOptions#BUILD_FEATURE} tant que le locataire n'a ni dépôt de destination ni identifiant
     * de poussée (métadonnées posées par l'administrateur de la plateforme), ou que la plateforme n'a pas d'index
     * de paquets : la fonction existe, elle est éteinte pour lui.
     */
    private Mono<Void> buildsEnabled(Tenant tenant) {
        if (RuntimeBuilds.repository(tenant).isEmpty() || RuntimeBuilds.secretId(tenant).isEmpty()) {
            log.info("Construction de runtime éteinte pour {} : métadonnées {} et {} à poser par l'administrateur de la plateforme",
                    tenant.getId(), RuntimeBuilds.KEY_REPOSITORY, RuntimeBuilds.KEY_SECRET);
            return Mono.error(() -> new FeatureDisabledException(RuntimeOptions.BUILD_FEATURE));
        }
        if (this.pipIndexUrl.isEmpty()) {
            log.info("Construction de runtime éteinte : graal.runtime.build.pip-index-url (GRAAL_RUNTIME_BUILD_PIP_INDEX_URL) est vide");
            return Mono.error(() -> new FeatureDisabledException(RuntimeOptions.BUILD_FEATURE));
        }
        if (!RuntimeBuilds.isRepository(RuntimeBuilds.repository(tenant).get())) {
            return Mono.error(() -> StandardErrorCodes.RUNTIME_BUILD_INVALID.wrapAsException(
                    "the tenant metadata " + RuntimeBuilds.KEY_REPOSITORY + " is not an image repository (host/path)"));
        }
        return Mono.empty();
    }

    @Override
    public Mono<Runtime> createRuntime(Tenant tenant, Runtime runtime) {
        Instant now = this.instantFactory.now();
        runtime.setUpdated(now);
        runtime.setCreated(now);
        runtime.setId(UUID.randomUUID().toString());
        runtime.setJobId(null);
        return isAdmin()
                .flatMap(isAdmin -> {
                    if (isAdmin && StringUtils.isBlank(runtime.getBase())) {
                        // Le catalogue : métadonnées seules, sans construction (la CI construit runtime-images/).
                        runtime.setTenantId(null);
                        runtime.setProjectId(null);
                        return this.runtimeMetadataRepositoryAdapter.createRuntime(tenant, runtime);
                    }
                    // ADR 0097 : un runtime du LOCATAIRE (base de la plateforme + paquets pip). Le chemin kaniko de la
                    // dette 53 (Dockerfile libre, job gcr.io/kaniko-project/executor) reste retiré.
                    return asTenantAdmin(tenant, buildsEnabled(tenant)
                            .then(Mono.defer(() -> checkTenantRuntime(runtime)))
                            .then(Mono.defer(() -> this.projectManagerInputPort.findProjectById(tenant, runtime.getProjectId())))
                            .switchIfEmpty(Mono.error(() -> StandardErrorCodes.RUNTIME_BUILD_INVALID.wrapAsException(
                                    "project " + runtime.getProjectId() + " does not exist")))
                            .flatMap(project -> {
                                runtime.setTenantId(tenant.getId());
                                runtime.setEnabled(true);
                                return this.runtimeMetadataRepositoryAdapter.createRuntime(tenant, runtime);
                            }));
                });
    }

    private Mono<Void> checkTenantRuntime(Runtime runtime) {
        if (StringUtils.isNotBlank(runtime.getDockerfile()) || StringUtils.isNotBlank(runtime.getScript())) {
            return Mono.error(() -> StandardErrorCodes.RUNTIME_BUILD_INVALID.wrapAsException(
                    "a tenant runtime has no Dockerfile nor script: it is a platform base plus pip dependencies (versions)"));
        }
        if (StringUtils.isBlank(runtime.getName()) || StringUtils.isBlank(runtime.getTechnicalName())) {
            return Mono.error(() -> StandardErrorCodes.MISSING_PARAMETER.wrapAsException(StringUtils.isBlank(runtime.getName()) ? "name" : "technical_name"));
        }
        if (StringUtils.isBlank(runtime.getProjectId())) {
            return Mono.error(() -> StandardErrorCodes.MISSING_PARAMETER.wrapAsException("project_id"));
        }
        if (StringUtils.isBlank(runtime.getBase())) {
            return Mono.error(() -> StandardErrorCodes.MISSING_PARAMETER.wrapAsException("base"));
        }
        if (!this.bases.contains(runtime.getBase().strip())) {
            return Mono.error(() -> StandardErrorCodes.RUNTIME_BUILD_INVALID.wrapAsException(
                    "base " + runtime.getBase() + " is not a platform base (allowed: " + String.join(", ", this.bases) + ")"));
        }
        runtime.setBase(runtime.getBase().strip());
        return Mono.empty();
    }

    @Override
    public Mono<Runtime> updateRuntime(Tenant tenant, Runtime oldRuntime, Runtime newRuntime) {
        // Ce qu'un PATCH ne change jamais : l'identité, le propriétaire, le projet, la base, le job de construction.
        newRuntime.setId(oldRuntime.getId());
        newRuntime.setTenantId(oldRuntime.getTenantId());
        newRuntime.setProjectId(oldRuntime.getProjectId());
        newRuntime.setBase(oldRuntime.getBase());
        newRuntime.setJobId(oldRuntime.getJobId());
        newRuntime.setCreated(oldRuntime.getCreated());
        newRuntime.setUpdated(this.instantFactory.now());
        if (oldRuntime.getTenantId() != null) {
            if (StringUtils.isNotBlank(newRuntime.getDockerfile()) || StringUtils.isNotBlank(newRuntime.getScript())) {
                return Mono.error(() -> StandardErrorCodes.RUNTIME_BUILD_INVALID.wrapAsException("a tenant runtime has no Dockerfile nor script"));
            }
            return asTenantAdmin(tenant, this.runtimeMetadataRepositoryAdapter.updateRuntime(tenant, newRuntime));
        }
        return isAdmin()
                .flatMap(isAdmin -> {
                    if (isAdmin) {
                        return this.runtimeMetadataRepositoryAdapter.updateRuntime(tenant, newRuntime);
                    }
                    return Mono.error(StandardErrorCodes.UNAUTHORIZED.wrapAsException());
                });
    }

    @Override
    public Mono<Runtime> deleteRuntimeById(Tenant tenant, String id) {
        return this.runtimeMetadataRepositoryAdapter.findRuntimeById(tenant, id)
                .flatMap(r -> {
                    Mono<Runtime> delete = this.runtimeMetadataRepositoryAdapter.findVersionsByRuntimeId(tenant, id)
                            .concatMap(v -> this.runtimeMetadataRepositoryAdapter.deleteDependenciesByRuntimeVersionId(tenant, v.getId()))
                            .then(this.runtimeMetadataRepositoryAdapter.deleteVersionByRuntimeId(tenant, id))
                            .then(this.runtimeMetadataRepositoryAdapter.deleteRuntimeById(tenant, id))
                            .thenReturn(r);
                    if (r.getTenantId() == null) {
                        return isAdmin().flatMap(isAdmin -> isAdmin ? delete : Mono.error(StandardErrorCodes.UNAUTHORIZED.wrapAsException()));
                    }
                    // Un runtime du locataire : son job de construction (et donc ses builds) part avec lui. Les images
                    // déjà poussées restent dans le registre, sous sa rétention (ADR 0097, « ce qui reste »).
                    Mono<?> job = StringUtils.isBlank(r.getJobId()) ? Mono.empty()
                            // Borné : supprimer un job nettoie ses objets sur CHAQUE cluster du locataire, et un
                            // apiserver injoignable faisait attendre la suppression du runtime plus de 5 min
                            // (mesuré sur k3d le 2026-10-27). Le runtime part ; le job, s'il reste, est journalisé.
                            : this.jobManagerInputPort.deleteJobByJobId(tenant, r.getJobId())
                            .timeout(java.time.Duration.ofSeconds(60)).onErrorResume(e -> {
                                log.warn("Runtime {} : son job de construction {} n'a pas pu être supprimé : {}", id, r.getJobId(), e.getMessage());
                                return Mono.empty();
                            });
                    return asTenantAdmin(tenant, job.then(delete))
                            .flatMap(deleted -> this.runtimeRegistryAdapter.deleteRuntime(tenant, deleted).thenReturn(deleted));
                });
    }

    // --- versions ---------------------------------------------------------------------------------

    @Override
    public Mono<RuntimeVersion> createVersionForRuntime(Tenant tenant, String runtimeId, RuntimeVersion runtimeVersion) {
        Instant now = this.instantFactory.now();
        runtimeVersion.setUpdated(now);
        runtimeVersion.setCreated(now);
        runtimeVersion.setId(UUID.randomUUID().toString());
        runtimeVersion.setImage(null);
        runtimeVersion.setBuildId(null);
        return this.runtimeMetadataRepositoryAdapter.findRuntimeById(tenant, runtimeId)
                .switchIfEmpty(Mono.error(() -> StandardErrorCodes.RUNTIME_NOT_FOUND.wrapAsException(runtimeId)))
                .flatMap(runtime -> {
                    if (runtime.getTenantId() == null) {
                        return isAdmin().flatMap(isAdmin -> isAdmin
                                ? this.runtimeMetadataRepositoryAdapter.createVersionForRuntime(tenant, runtimeId, runtimeVersion)
                                : Mono.error(StandardErrorCodes.UNAUTHORIZED.wrapAsException()));
                    }
                    return asTenantAdmin(tenant, Mono.defer(() -> {
                        if (StringUtils.isBlank(runtimeVersion.getName()) || StringUtils.isBlank(runtimeVersion.getTechnicalName())) {
                            return Mono.error(StandardErrorCodes.MISSING_PARAMETER.wrapAsException(
                                    StringUtils.isBlank(runtimeVersion.getName()) ? "name" : "technical_name"));
                        }
                        List<Dependency> dependencies = RuntimeBuilds.validate(runtimeVersion.getDependencies());
                        dependencies.forEach(d -> d.setId(UUID.randomUUID().toString()));
                        runtimeVersion.setDependencies(dependencies);
                        runtimeVersion.setEnabled(true);
                        return this.runtimeMetadataRepositoryAdapter.createVersionForRuntime(tenant, runtimeId, runtimeVersion)
                                .flatMap(v -> this.runtimeMetadataRepositoryAdapter.createDependencies(tenant, v.getId(), dependencies).thenReturn(v));
                    }));
                });
    }

    @Override
    public Mono<RuntimeVersion> updateRuntimeVersion(Tenant tenant, Runtime runtime, RuntimeVersion oldRuntimeVersion, RuntimeVersion newRuntimeVersion) {
        newRuntimeVersion.setId(oldRuntimeVersion.getId());
        newRuntimeVersion.setUpdated(this.instantFactory.now());
        if (runtime.getTenantId() != null) {
            // Les dépendances d'une version ne changent pas : une autre liste est une autre version.
            return asTenantAdmin(tenant, this.runtimeMetadataRepositoryAdapter.updateRuntimeVersion(tenant, runtime, newRuntimeVersion));
        }
        return isAdmin()
                .flatMap(isAdmin -> {
                    if (isAdmin) {
                        return this.runtimeMetadataRepositoryAdapter.updateRuntimeVersion(tenant, runtime, newRuntimeVersion);
                    }
                    return Mono.error(StandardErrorCodes.UNAUTHORIZED.wrapAsException());
                });
    }

    @Override
    public Mono<RuntimeVersion> deleteVersionByRuntimeIdAndRuntimeVersionId(Tenant tenant, String runtimeId, String versionId) {
        return this.runtimeMetadataRepositoryAdapter.findRuntimeById(tenant, runtimeId)
                .flatMap(runtime -> this.runtimeMetadataRepositoryAdapter.findVersionByRuntimeIdAndRuntimeVersionId(tenant, runtimeId, versionId)
                        .flatMap(v -> {
                            Mono<RuntimeVersion> delete = this.runtimeMetadataRepositoryAdapter.deleteDependenciesByRuntimeVersionId(tenant, versionId)
                                    .then(this.runtimeMetadataRepositoryAdapter.deleteVersionByRuntimeIdAndRuntimeVersionId(tenant, runtimeId, versionId))
                                    .thenReturn(v);
                            if (runtime.getTenantId() != null) {
                                return asTenantAdmin(tenant, delete);
                            }
                            return isAdmin().flatMap(isAdmin -> isAdmin ? delete : Mono.error(StandardErrorCodes.UNAUTHORIZED.wrapAsException()));
                        }));
    }

    /** Les versions d'un runtime VISIBLE de ce locataire (catalogue ou le sien) : sinon rien, jamais celles d'un autre. */
    @Override
    public Flux<RuntimeVersion> findVersionsByRuntimeId(Tenant tenant, String runtimeId) {
        return this.runtimeMetadataRepositoryAdapter.findRuntimeById(tenant, runtimeId)
                .flatMapMany(r -> this.runtimeMetadataRepositoryAdapter.findVersionsByRuntimeId(tenant, runtimeId));
    }

    @Override
    public Mono<RuntimeVersion> findVersionByRuntimeIdAndRuntimeVersionId(Tenant tenant, String runtimeId, String runtimeVersionId) {
        return this.runtimeMetadataRepositoryAdapter.findRuntimeById(tenant, runtimeId)
                .flatMap(r -> this.runtimeMetadataRepositoryAdapter.findVersionByRuntimeIdAndRuntimeVersionId(tenant, runtimeId, runtimeVersionId))
                .flatMap(v -> this.runtimeMetadataRepositoryAdapter.findDependenciesByRuntimeVersionId(tenant, v.getId()).collectList()
                        .map(dependencies -> {
                            v.setDependencies(dependencies.isEmpty() ? null : dependencies);
                            return v;
                        }));
    }

    @Override
    public Flux<Dependency> findDependenciesByRuntimeVersionId(Tenant tenant, String runtimeId, String runtimeVersionId) {
        return this.runtimeMetadataRepositoryAdapter.findRuntimeById(tenant, runtimeId)
                .flatMap(r -> this.runtimeMetadataRepositoryAdapter.findVersionByRuntimeIdAndRuntimeVersionId(tenant, runtimeId, runtimeVersionId))
                .flatMapMany(v -> this.runtimeMetadataRepositoryAdapter.findDependenciesByRuntimeVersionId(tenant, runtimeVersionId));
    }

    // --- constructions ----------------------------------------------------------------------------

    @Override
    public Mono<JobRun> buildRuntime(Tenant tenant, String id) {
        return buildRuntime(tenant, id, null, null);
    }

    /**
     * Construit la version {@code versionId} (la plus récente si absente) d'un runtime DU LOCATAIRE sur
     * l'infrastructure {@code infrastructureId} (ADR 0097) : un run du job de construction, que l'ordonnanceur
     * rend en Job PSA {@code restricted} (installation pip dans la base, puis {@code crane append} et poussée).
     * Le statut et le journal sont ceux du run ; l'image épinglée arrive dans la version à la fin
     * ({@link #recordBuild}).
     */
    @Override
    public Mono<JobRun> buildRuntime(Tenant tenant, String id, String versionId, String infrastructureId) {
        return this.runtimeMetadataRepositoryAdapter.findRuntimeById(tenant, id)
                .flatMap(runtime -> {
                    if (runtime.getTenantId() == null) {
                        return Mono.error(StandardErrorCodes.RUNTIME_BUILD_INVALID.wrapAsException(
                                "runtime " + id + " belongs to the platform catalog, built by the platform CI (runtime-images/), not by PATCH …/builds"));
                    }
                    return asTenantAdmin(tenant, buildsEnabled(tenant)
                            .then(Mono.defer(() -> StringUtils.isBlank(infrastructureId)
                                    ? Mono.error(StandardErrorCodes.MISSING_PARAMETER.wrapAsException("infrastructure_id"))
                                    : Mono.empty()))
                            .then(Mono.defer(() -> version(tenant, runtime, versionId)))
                            .flatMap(version -> this.runtimeMetadataRepositoryAdapter.findDependenciesByRuntimeVersionId(tenant, version.getId()).collectList()
                                    .flatMap(dependencies -> {
                                        List<String> requirements = RuntimeBuilds.requirements(dependencies);
                                        String baseImage = this.runtimeImageAdapter.image(runtime.getBase())
                                                .orElseThrow(() -> new FeatureDisabledException("runtime-image/" + runtime.getBase()));
                                        // L'outil qui assemble et pousse (runtime-images/image-builder) : 501 AVANT tout run.
                                        this.runtimeImageAdapter.image(IMAGE_BUILDER)
                                                .orElseThrow(() -> new FeatureDisabledException("runtime-image/" + IMAGE_BUILDER));
                                        String repository = RuntimeBuilds.target(RuntimeBuilds.repository(tenant).orElseThrow(), runtime.getId());
                                        Map<String, Object> spec = RuntimeBuilds.spec(runtime.getId(), version.getId(), runtime.getBase(),
                                                baseImage, repository, requirements);
                                        return clientOwner().defaultIfEmpty("").flatMap(owner ->
                                                buildJob(tenant, runtime, owner).flatMap(job -> launch(tenant, runtime, version, job, infrastructureId, spec, owner)));
                                    })));
                });
    }

    private Mono<RuntimeVersion> version(Tenant tenant, Runtime runtime, String versionId) {
        if (StringUtils.isNotBlank(versionId)) {
            return this.runtimeMetadataRepositoryAdapter.findVersionByRuntimeIdAndRuntimeVersionId(tenant, runtime.getId(), versionId)
                    .switchIfEmpty(Mono.error(() -> StandardErrorCodes.RUNTIMEVERSION_NOT_FOUND.wrapAsException(versionId)));
        }
        return this.runtimeMetadataRepositoryAdapter.findVersionsByRuntimeId(tenant, runtime.getId())
                .sort(Comparator.comparing(RuntimeVersion::getCreated, Comparator.nullsFirst(Comparator.naturalOrder())).reversed())
                .next()
                .switchIfEmpty(Mono.error(() -> StandardErrorCodes.MISSING_PARAMETER.wrapAsException("version_id")));
    }

    /**
     * Le propriétaire du job et du run de construction quand l'appelant est un jeton MACHINE : lui-même ({@code azp}).
     * {@link JobManager} exige d'un client qu'il se nomme ({@code checkClientOwner}) ; sans cela, toute construction
     * demandée par une Application ou un agent sortait en 400 {@code MISSING_OWNER} (mesuré sur dev le 2026-11-08,
     * jeton {@code graal-seed}). Vide pour un utilisateur : {@link JobManager} pose alors son identifiant.
     */
    static Mono<String> clientOwner() {
        return ReactiveSecurityContextHolder.getContext()
                .mapNotNull(SecurityContext::getAuthentication)
                .filter(InternalAuthentication.class::isInstance)
                .map(InternalAuthentication.class::cast)
                .filter(a -> AuthenticationType.CLIENT.equals(a.getType()))
                .mapNotNull(AbstractRbacService::principalIdOf);
    }

    /** Le job de construction du runtime (un par runtime, dans son projet) ; créé à la première construction. */
    private Mono<Job> buildJob(Tenant tenant, Runtime runtime, String owner) {
        Mono<Job> existing = StringUtils.isBlank(runtime.getJobId()) ? Mono.empty()
                : this.jobManagerInputPort.findJobByJobId(tenant, runtime.getJobId()).onErrorResume(e -> Mono.empty());
        return existing.switchIfEmpty(Mono.defer(() -> this.projectManagerInputPort.findProjectById(tenant, runtime.getProjectId())
                .switchIfEmpty(Mono.error(() -> StandardErrorCodes.RUNTIME_BUILD_INVALID.wrapAsException(
                        "the project " + runtime.getProjectId() + " of runtime " + runtime.getId() + " does not exist anymore")))
                .flatMap(project -> {
                    Job job = new Job();
                    job.setName("runtime-build " + runtime.getTechnicalName());
                    job.setDescription("Construction de l'image du runtime " + runtime.getName() + " (ADR 0097)");
                    job.setMaxRetries(0);
                    job.setOwner(StringUtils.trimToNull(owner));
                    // `system`, comme les jobs de script d'un workflow : hors des listes de jobs du projet (scope
                    // `user`), ses runs n'apparaissent que comme constructions du runtime. Colonne NOT NULL.
                    job.setScope(BUILD_JOB_SCOPE);
                    job.setTimeoutSeconds(this.timeoutSeconds);
                    job.setMetadata(new Metadata());
                    RuntimeOptions options = new RuntimeOptions();
                    options.setTechnicalName(runtime.getTechnicalName());
                    options.setInstanceType(this.instanceType);
                    job.setOptions(options);
                    return this.jobManagerInputPort.createJob(tenant, project, job)
                            .contextWrite(ctx -> ctx.put(RuntimeBuilds.InternalLaunch.class, new RuntimeBuilds.InternalLaunch()));
                })
                .flatMap(job -> this.runtimeMetadataRepositoryAdapter.setJobId(tenant, runtime.getId(), job.getId()).thenReturn(job))));
    }

    private Mono<JobRun> launch(Tenant tenant, Runtime runtime, RuntimeVersion version, Job job, String infrastructureId, Map<String, Object> spec,
                                String owner) {
        JobRun run = new JobRun();
        run.setOwner(StringUtils.trimToNull(owner));
        run.setName("Build " + runtime.getTechnicalName() + " " + version.getTechnicalName());
        run.setInfrastructureId(infrastructureId);
        run.setParameters(List.of(version.getId()));
        Metadata metadata = new Metadata();
        metadata.set(RuntimeBuilds.RUN_METADATA, spec);
        run.setMetadata(metadata);
        return this.jobManagerInputPort.createRunForJob(tenant, job.getId(), run)
                .contextWrite(ctx -> ctx.put(RuntimeBuilds.InternalLaunch.class, new RuntimeBuilds.InternalLaunch()));
    }

    @Override
    public Flux<JobRun> findBuildsForRuntime(Tenant tenant, String id) {
        return this.runtimeMetadataRepositoryAdapter.findRuntimeById(tenant, id)
                .filter(r -> StringUtils.isNotBlank(r.getJobId()))
                .flatMapMany(r -> this.jobManagerInputPort.findRunsByJobId(tenant, r.getJobId()));
    }

    @Override
    public Mono<JobRun> findBuildByRuntimeIdAndBuildId(Tenant tenant, String runtimeId, String buildId) {
        return this.runtimeMetadataRepositoryAdapter.findRuntimeById(tenant, runtimeId)
                .filter(r -> StringUtils.isNotBlank(r.getJobId()))
                .flatMap(r -> this.jobManagerInputPort.findRunByJobIdAndRunId(tenant, r.getJobId(), buildId));
    }

    /**
     * La fin d'un run de construction (appelé par {@code EventManager} sur {@code complete}) : l'image publiée
     * par le conteneur de poussée, ÉPINGLÉE par digest, part dans la version. Le dépôt est recalculé depuis les
     * métadonnées du LOCATAIRE et l'id du runtime — jamais lu dans le run : seul le digest vient du journal du
     * conteneur de la plateforme. Isolé : un échec ici ne change pas le statut du run.
     */
    @Override
    public Mono<Void> recordBuild(Tenant tenant, Job job, JobRun run, Map<String, Object> results) {
        if (job == null || !(job.getOptions() instanceof RuntimeOptions)) {
            return Mono.empty();
        }
        Optional<Map<String, Object>> spec = RuntimeBuilds.specOf(run);
        Optional<String> repository = RuntimeBuilds.repository(tenant);
        if (spec.isEmpty() || repository.isEmpty() || !(spec.get().get("runtime_id") instanceof String runtimeId)
                || !(spec.get().get("version_id") instanceof String versionId)) {
            log.warn("Construction {} : spécification ou dépôt du locataire absents, aucune image recopiée", run == null ? null : run.getId());
            return Mono.empty();
        }
        Map<String, Object> trusted = new java.util.HashMap<>(spec.get());
        trusted.put(RuntimeBuilds.SPEC_TARGET_REPOSITORY, RuntimeBuilds.target(repository.get(), runtimeId));
        Optional<String> image = RuntimeBuilds.builtImage(trusted, results);
        if (image.isEmpty()) {
            log.warn("Construction {} : aucun digest sha256 publié par le conteneur de poussée", run.getId());
            return Mono.empty();
        }
        return this.runtimeMetadataRepositoryAdapter.recordVersionImage(tenant, runtimeId, versionId, image.get(), run.getId())
                .doOnNext(n -> log.info("Construction {} : version {} du runtime {} → {} ({} ligne)", run.getId(), versionId, runtimeId, image.get(), n))
                .then();
    }
}
