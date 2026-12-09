package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.FeatureDisabledException;
import graal.systems.core.InternalException;
import graal.systems.core.Metadata;
import graal.systems.core.SharedConstants;
import graal.systems.core.Tenant;
import graal.systems.core.date.DefaultInstantFactory;
import graal.systems.security.rbac.RbacService;
import graal.systems.system.Dependency;
import graal.systems.system.Job;
import graal.systems.system.JobRun;
import graal.systems.system.Project;
import graal.systems.system.Runtime;
import graal.systems.system.RuntimeBuilds;
import graal.systems.system.RuntimeOptions;
import graal.systems.system.RuntimeVersion;
import graal.systems.system.adapter.RuntimeImageAdapter;
import graal.systems.system.adapter.RuntimeMetadataRepositoryAdapter;
import graal.systems.system.port.JobManagerInputPort;
import graal.systems.system.port.ProjectManagerInputPort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;

/**
 * ADR 0097 (2026-10-27) : la construction d'image de runtime PAR LE LOCATAIRE, côté domaine. Le chemin kaniko de
 * la dette 53 (Dockerfile libre, job {@code gcr.io/kaniko-project/executor}) reste retiré : un runtime du locataire
 * est une base de la plateforme plus des paquets pip épinglés, et ne se construit que par
 * {@code PATCH /runtimes/{id}/builds}. Chaque refus est nommé ; rien n'est écrit avant les contrôles.
 */
class RuntimeBuildDomainTest {

    private static final String REPOSITORY = "registry.example.com/graal-builds/energie-demo";
    private static final String BASE_IMAGE = "registry.example.com/graal-runtime/python:245e@sha256:" + "c".repeat(64);
    private static final String BUILDER_IMAGE = "registry.example.com/graal-runtime/image-builder:1@sha256:" + "b".repeat(64);

    private Tenant tenant;
    private RuntimeMetadataRepositoryAdapter repository;
    private JobManagerInputPort jobs;
    private ProjectManagerInputPort projects;
    private RuntimeImageAdapter images;

    @BeforeEach
    void before() {
        this.tenant = new Tenant();
        this.tenant.setId("energie-demo");
        this.tenant.setMetadata(new Metadata());
        this.repository = Mockito.mock(RuntimeMetadataRepositoryAdapter.class);
        this.jobs = Mockito.mock(JobManagerInputPort.class);
        this.projects = Mockito.mock(ProjectManagerInputPort.class);
        this.images = Mockito.mock(RuntimeImageAdapter.class);
        Mockito.when(this.images.image("python")).thenReturn(Optional.of(BASE_IMAGE));
        Mockito.when(this.images.image("image-builder")).thenReturn(Optional.of(BUILDER_IMAGE));
    }

    private void configured() {
        this.tenant.getMetadata().set(RuntimeBuilds.KEY_REPOSITORY, REPOSITORY + "/");
        this.tenant.getMetadata().set(RuntimeBuilds.KEY_SECRET, "secret-push");
    }

    private RuntimeManager manager(RbacService rbac, String pipIndexUrl) {
        return new RuntimeManager(this.repository, null, this.jobs, this.projects, this.images, new DefaultInstantFactory(), rbac,
                "python", pipIndexUrl, "Standard_General_G1_v1", 1800);
    }

    private RuntimeManager manager(RbacService rbac) {
        return manager(rbac, "https://packages.build.operateur.com/pypi/pypi-org/simple/");
    }

    /** Administrateur de la plateforme ou non ; administrateur du locataire ({@code /tenant/admin}) ou non. */
    @SuppressWarnings("unchecked")
    private static RbacService rbac(boolean platformAdmin, boolean tenantAdmin) {
        RbacService rbac = Mockito.mock(RbacService.class);
        Mockito.when(rbac.isPlatformAdministrator()).thenReturn(Mono.just(platformAdmin));
        Mockito.when(rbac.doIfPermission(any(Tenant.class), anyString(), anyString(), anyString(), any(Mono.class)))
                .thenAnswer(i -> tenantAdmin ? i.getArgument(4) : Mono.error(new InternalException(new graal.systems.core.Error())));
        return rbac;
    }

    private static JwtAuthenticationToken user(String realm) {
        Jwt jwt = Jwt.withTokenValue("t").header("alg", "none")
                .issuer("https://auth.graal.test/realms/" + realm).subject("alice").build();
        return new JwtAuthenticationToken(jwt);
    }

    private static void assertDisabled(Throwable e, String feature) {
        assertThat(e).isInstanceOfSatisfying(FeatureDisabledException.class, f -> assertThat(f.getFeature()).isEqualTo(feature));
    }

    private static void assertCode(Throwable e, String code) {
        assertThat(e).isInstanceOfSatisfying(InternalException.class, i -> assertThat(i.getError().getCode()).isEqualTo(code));
    }

    private Runtime tenantRuntime() {
        Runtime runtime = new Runtime();
        runtime.setId("rt-1");
        runtime.setName("Pandas 2");
        runtime.setTechnicalName("pandas-2");
        runtime.setTenantId("energie-demo");
        runtime.setProjectId("p-1");
        runtime.setBase("python");
        return runtime;
    }

    private static Dependency dependency(String name, String version) {
        Dependency d = new Dependency();
        d.setReference(name);
        d.setVersion(version);
        return d;
    }

    // --- création ---------------------------------------------------------------------------------

    @Test
    @DisplayName("POST /runtimes par l'administrateur de la plateforme sans base : le catalogue, métadonnées seules, comme avant")
    void thePlatformAdminStillDeclaresTheCatalog() {
        Mockito.when(this.repository.createRuntime(any(), any())).thenAnswer(i -> Mono.just(i.getArgument(1)));
        Runtime runtime = new Runtime();
        runtime.setName("rt");
        StepVerifier.create(manager(rbac(true, false)).createRuntime(this.tenant, runtime)
                        .contextWrite(ReactiveSecurityContextHolder.withAuthentication(user(SharedConstants.ADMIN_REALM))))
                .assertNext(r -> {
                    assertThat(r.getJobId()).as("aucun job de construction").isNull();
                    assertThat(r.getTenantId()).as("catalogue").isNull();
                    assertThat(r.getScope()).isEqualTo(Runtime.SCOPE_PLATFORM);
                })
                .verifyComplete();
    }

    @Test
    @DisplayName("POST /runtimes par un locataire sans dépôt ni identifiant de poussée : 501 runtime-build, rien d'écrit")
    void aTenantWithoutBuildConfigurationGets501() {
        Runtime runtime = tenantRuntime();
        runtime.setTenantId(null);
        StepVerifier.create(manager(rbac(false, true)).createRuntime(this.tenant, runtime))
                .verifyErrorSatisfies(e -> assertDisabled(e, RuntimeOptions.BUILD_FEATURE));
        Mockito.verifyNoInteractions(this.repository);
    }

    @Test
    @DisplayName("POST /runtimes sans index pip de la plateforme : 501 runtime-build (jamais PyPI direct)")
    void noPackageIndexIs501() {
        configured();
        StepVerifier.create(manager(rbac(false, true), "").createRuntime(this.tenant, tenantRuntime()))
                .verifyErrorSatisfies(e -> assertDisabled(e, RuntimeOptions.BUILD_FEATURE));
        Mockito.verifyNoInteractions(this.repository);
    }

    @Test
    @DisplayName("POST /runtimes d'un locataire avec un Dockerfile : 400, le chemin kaniko reste retiré (dette 53)")
    void aDockerfileIsRefused() {
        configured();
        Runtime runtime = tenantRuntime();
        runtime.setDockerfile("FROM python:3.11\nRUN apt-get install -y gcc");
        StepVerifier.create(manager(rbac(false, true)).createRuntime(this.tenant, runtime))
                .verifyErrorSatisfies(e -> assertCode(e, "RUNTIME_BUILD_INVALID"));
        Mockito.verifyNoInteractions(this.repository);
    }

    @Test
    @DisplayName("POST /runtimes d'un locataire sur une base hors liste : 400, la base est un NOM de la table, jamais une image")
    void anImageReferenceIsNotABase() {
        configured();
        Runtime runtime = tenantRuntime();
        runtime.setBase("docker.io/library/python:3.11");
        StepVerifier.create(manager(rbac(false, true)).createRuntime(this.tenant, runtime))
                .verifyErrorSatisfies(e -> assertCode(e, "RUNTIME_BUILD_INVALID"));
    }

    @Test
    @DisplayName("POST /runtimes par un membre qui n'administre pas le locataire : refusé, rien d'écrit")
    void aMemberIsRefused() {
        configured();
        StepVerifier.create(manager(rbac(false, false)).createRuntime(this.tenant, tenantRuntime()))
                .verifyError(InternalException.class);
        Mockito.verifyNoInteractions(this.repository);
    }

    @Test
    @DisplayName("POST /runtimes par l'administrateur du locataire : propriétaire = le locataire de l'appel, jamais celui du corps")
    void theOwnerIsTheCallingTenant() {
        configured();
        Mockito.when(this.projects.findProjectById(any(), eq("p-1"))).thenReturn(Mono.just(new Project()));
        Mockito.when(this.repository.createRuntime(any(), any())).thenAnswer(i -> Mono.just(i.getArgument(1)));
        Runtime runtime = tenantRuntime();
        runtime.setTenantId("un-autre-locataire");
        StepVerifier.create(manager(rbac(false, true)).createRuntime(this.tenant, runtime))
                .assertNext(r -> {
                    assertThat(r.getTenantId()).isEqualTo("energie-demo");
                    assertThat(r.getScope()).isEqualTo(Runtime.SCOPE_TENANT);
                    assertThat(r.getJobId()).isNull();
                })
                .verifyComplete();
    }

    // --- versions ---------------------------------------------------------------------------------

    @Test
    @DisplayName("POST …/versions d'un runtime du locataire : dépendances validées (version EXACTE) et écrites avec la version")
    void aVersionCarriesPinnedDependencies() {
        Mockito.when(this.repository.findRuntimeById(any(), eq("rt-1"))).thenReturn(Mono.just(tenantRuntime()));
        Mockito.when(this.repository.createVersionForRuntime(any(), eq("rt-1"), any())).thenAnswer(i -> Mono.just(i.getArgument(2)));
        Mockito.when(this.repository.createDependencies(any(), anyString(), any())).thenReturn(Mono.empty());
        RuntimeVersion version = new RuntimeVersion();
        version.setName("v1");
        version.setTechnicalName("v1");
        version.setImage("registry.example.com/ailleurs@sha256:" + "0".repeat(64));
        version.setDependencies(List.of(dependency("pandas", "2.2.3"), dependency("pyarrow", "17.0.0")));
        StepVerifier.create(manager(rbac(false, true)).createVersionForRuntime(this.tenant, "rt-1", version))
                .assertNext(v -> {
                    assertThat(v.getImage()).as("l'image n'est jamais écrite par l'appelant").isNull();
                    assertThat(v.getDependencies()).extracting(Dependency::getReference).containsExactly("pandas", "pyarrow");
                })
                .verifyComplete();
        Mockito.verify(this.repository).createDependencies(any(), anyString(), Mockito.argThat(l -> l.size() == 2));

        version.setDependencies(List.of(dependency("pandas", ">=2")));
        StepVerifier.create(manager(rbac(false, true)).createVersionForRuntime(this.tenant, "rt-1", version))
                .verifyErrorSatisfies(e -> assertCode(e, "RUNTIME_BUILD_INVALID"));
    }

    @Test
    @DisplayName("Les versions d'un runtime INVISIBLE (d'un autre locataire) : rien, jamais ses versions")
    void versionsOfAnInvisibleRuntimeAreEmpty() {
        Mockito.when(this.repository.findRuntimeById(any(), eq("rt-autre"))).thenReturn(Mono.empty());
        StepVerifier.create(manager(rbac(false, false)).findVersionsByRuntimeId(this.tenant, "rt-autre")).verifyComplete();
        StepVerifier.create(manager(rbac(false, false)).findDependenciesByRuntimeVersionId(this.tenant, "rt-autre", "v")).verifyComplete();
        Mockito.verify(this.repository, Mockito.never()).findVersionsByRuntimeId(any(), anyString());
    }

    // --- construction -----------------------------------------------------------------------------

    @Test
    @DisplayName("PATCH …/builds d'un runtime du CATALOGUE : 400, le catalogue est construit par la CI de la plateforme")
    void theCatalogIsNotBuiltHere() {
        Runtime catalog = tenantRuntime();
        catalog.setTenantId(null);
        Mockito.when(this.repository.findRuntimeById(any(), eq("rt-1"))).thenReturn(Mono.just(catalog));
        StepVerifier.create(manager(rbac(true, true)).buildRuntime(this.tenant, "rt-1", null, "infra-1"))
                .verifyErrorSatisfies(e -> assertCode(e, "RUNTIME_BUILD_INVALID"));
        Mockito.verifyNoInteractions(this.jobs);
    }

    @Test
    @DisplayName("PATCH …/builds sans outil de construction configuré : 501 runtime-image/image-builder, aucun run")
    void noBuilderImageIs501() {
        configured();
        Mockito.when(this.images.image("image-builder")).thenReturn(Optional.empty());
        stubVersion();
        StepVerifier.create(manager(rbac(false, true)).buildRuntime(this.tenant, "rt-1", null, "infra-1"))
                .verifyErrorSatisfies(e -> assertDisabled(e, "runtime-image/image-builder"));
        Mockito.verifyNoInteractions(this.jobs);
    }

    @Test
    @DisplayName("PATCH …/builds sans infrastructure : 400 MISSING_PARAMETER infrastructure_id")
    void anInfrastructureIsRequired() {
        configured();
        stubVersion();
        StepVerifier.create(manager(rbac(false, true)).buildRuntime(this.tenant, "rt-1", null, null))
                .verifyErrorSatisfies(e -> assertCode(e, "MISSING_PARAMETER"));
        Mockito.verifyNoInteractions(this.jobs);
    }

    private void stubVersion() {
        Mockito.when(this.repository.findRuntimeById(any(), eq("rt-1"))).thenReturn(Mono.just(tenantRuntime()));
        RuntimeVersion older = new RuntimeVersion();
        older.setId("v0");
        older.setTechnicalName("v0");
        older.setCreated(Instant.parse("2026-10-01T00:00:00Z"));
        RuntimeVersion latest = new RuntimeVersion();
        latest.setId("v1");
        latest.setTechnicalName("v1");
        latest.setCreated(Instant.parse("2026-10-27T00:00:00Z"));
        Mockito.when(this.repository.findVersionsByRuntimeId(any(), eq("rt-1"))).thenReturn(Flux.just(older, latest));
        Mockito.when(this.repository.findDependenciesByRuntimeVersionId(any(), eq("v1")))
                .thenReturn(Flux.just(dependency("pandas", "2.2.3"), dependency("tabulate", "0.9.0")));
    }

    @Test
    @DisplayName("PATCH …/builds : job de construction créé (une fois) dans le projet du runtime, run lancé sous le marqueur interne avec la spécification calculée")
    void aBuildLaunchesARunWithItsSpecification() {
        configured();
        stubVersion();
        Mockito.when(this.projects.findProjectById(any(), eq("p-1"))).thenReturn(Mono.just(new Project()));
        Job created = new Job();
        created.setId("job-build");
        Mockito.when(this.jobs.createJob(any(), any(), any())).thenAnswer(i -> Mono.deferContextual(ctx -> {
            assertThat(ctx.hasKey(RuntimeBuilds.InternalLaunch.class)).as("créé sous le marqueur interne").isTrue();
            Job job = i.getArgument(2);
            assertThat(job.getOptions()).isInstanceOf(RuntimeOptions.class);
            assertThat(job.getOptions().getDockerImage()).as("aucune image portée par le job").isNull();
            assertThat(job.getMaxRetries()).isZero();
            assertThat(job.getScope()).as("hors des listes de jobs du projet ; colonne NOT NULL").isEqualTo("system");
            return Mono.just(created);
        }));
        Mockito.when(this.repository.setJobId(any(), eq("rt-1"), eq("job-build"))).thenReturn(Mono.empty());
        ArgumentCaptor<JobRun> run = ArgumentCaptor.forClass(JobRun.class);
        Mockito.when(this.jobs.createRunForJob(any(), eq("job-build"), run.capture())).thenAnswer(i -> Mono.deferContextual(ctx -> {
            assertThat(ctx.hasKey(RuntimeBuilds.InternalLaunch.class)).as("lancé sous le marqueur interne").isTrue();
            return Mono.just(i.<JobRun>getArgument(2));
        }));

        StepVerifier.create(manager(rbac(false, true)).buildRuntime(this.tenant, "rt-1", null, "infra-1"))
                .assertNext(r -> assertThat(r.getInfrastructureId()).isEqualTo("infra-1"))
                .verifyComplete();

        Map<String, Object> spec = RuntimeBuilds.specOf(run.getValue()).orElseThrow();
        assertThat(spec).containsEntry("version_id", "v1").containsEntry("runtime_id", "rt-1")
                .containsEntry(RuntimeBuilds.SPEC_BASE_IMAGE, BASE_IMAGE)
                .containsEntry(RuntimeBuilds.SPEC_TARGET_REPOSITORY, REPOSITORY + "/runtime-rt-1")
                .containsEntry(RuntimeBuilds.SPEC_REQUIREMENTS, List.of("pandas==2.2.3", "tabulate==0.9.0"));
        assertThat(run.getValue().getParameters()).containsExactly("v1");
    }

    @Test
    @DisplayName("PATCH …/builds par un jeton MACHINE : il est le propriétaire du job et du run de construction (sinon 400 MISSING_OWNER) ; "
            + "par un utilisateur : aucun propriétaire posé ici, JobManager pose le sien")
    void aMachineTokenOwnsItsBuild() {
        configured();
        stubVersion();
        Mockito.when(this.projects.findProjectById(any(), eq("p-1"))).thenReturn(Mono.just(new Project()));
        ArgumentCaptor<Job> job = ArgumentCaptor.forClass(Job.class);
        Job created = new Job();
        created.setId("job-build");
        Mockito.when(this.jobs.createJob(any(), any(), job.capture())).thenReturn(Mono.just(created));
        Mockito.when(this.repository.setJobId(any(), eq("rt-1"), eq("job-build"))).thenReturn(Mono.empty());
        ArgumentCaptor<JobRun> run = ArgumentCaptor.forClass(JobRun.class);
        Mockito.when(this.jobs.createRunForJob(any(), eq("job-build"), run.capture())).thenAnswer(i -> Mono.just(i.<JobRun>getArgument(2)));

        Jwt jwt = Jwt.withTokenValue("t").header("alg", "none").issuer("https://auth.graal.test/realms/admin")
                .subject("service-account-graal-seed").claim("azp", "graal-seed").build();
        graal.systems.core.InternalAuthentication machine = new graal.systems.core.InternalAuthentication(
                "energie-demo", graal.systems.core.AuthenticationType.CLIENT, null, jwt, List.of(), false, null);
        StepVerifier.create(manager(rbac(false, true)).buildRuntime(this.tenant, "rt-1", null, "infra-1")
                        .contextWrite(ReactiveSecurityContextHolder.withAuthentication(machine)))
                .expectNextCount(1)
                .verifyComplete();
        assertThat(job.getValue().getOwner()).isEqualTo("graal-seed");
        assertThat(run.getValue().getOwner()).isEqualTo("graal-seed");

        graal.systems.core.User alice = new graal.systems.core.User();
        alice.setId("alice");
        graal.systems.core.InternalAuthentication human = new graal.systems.core.InternalAuthentication(
                "energie-demo", graal.systems.core.AuthenticationType.USER, alice, "alice", List.of(), false, null);
        Mockito.when(this.repository.findRuntimeById(any(), eq("rt-1"))).thenReturn(Mono.just(tenantRuntime()));
        StepVerifier.create(manager(rbac(false, true)).buildRuntime(this.tenant, "rt-1", null, "infra-1")
                        .contextWrite(ReactiveSecurityContextHolder.withAuthentication(human)))
                .expectNextCount(1)
                .verifyComplete();
        assertThat(job.getValue().getOwner()).isNull();
        assertThat(run.getValue().getOwner()).isNull();
    }

    // --- fin de construction ----------------------------------------------------------------------

    @Test
    @DisplayName("Fin de construction : l'image épinglée part dans la version ; le dépôt vient du LOCATAIRE, jamais du run")
    void theImageIsPinnedFromTheTenantRepository() {
        configured();
        Mockito.when(this.repository.recordVersionImage(any(), anyString(), anyString(), anyString(), anyString())).thenReturn(Mono.just(1L));
        Job job = new Job();
        job.setOptions(new RuntimeOptions());
        JobRun run = new JobRun();
        run.setId("run-9");
        run.setMetadata(new Metadata());
        Map<String, Object> forged = RuntimeBuilds.spec("rt-1", "v1", "python", BASE_IMAGE, "registry.example.com/graal-builds/un-autre/runtime-x", List.of("a==1"));
        run.getMetadata().set(RuntimeBuilds.RUN_METADATA, forged);
        String digest = "sha256:" + "a".repeat(64);

        StepVerifier.create(manager(rbac(false, false)).recordBuild(this.tenant, job, run, Map.of("digest", digest))).verifyComplete();
        Mockito.verify(this.repository).recordVersionImage(any(), eq("rt-1"), eq("v1"), eq(REPOSITORY + "/runtime-rt-1@" + digest), eq("run-9"));

        // Un digest mal formé n'est jamais recopié ; un job ordinaire n'est pas une construction.
        Mockito.clearInvocations(this.repository);
        StepVerifier.create(manager(rbac(false, false)).recordBuild(this.tenant, job, run, Map.of("digest", "sha256:court"))).verifyComplete();
        Job python = new Job();
        python.setOptions(new graal.systems.system.PythonOptions());
        StepVerifier.create(manager(rbac(false, false)).recordBuild(this.tenant, python, run, Map.of("digest", digest))).verifyComplete();
        Mockito.verifyNoInteractions(this.repository);
    }

    // --- le job de construction n'est pas un job public -------------------------------------------

    @Test
    @DisplayName("POST et PATCH d'un job de type runtime par l'API : 400 JOB_INVALID ; sous le marqueur interne : admis")
    void aRuntimeJobIsNotAPublicJob() {
        JobManager jobManager = new JobManager(new DefaultInstantFactory(), null, null, null, null, null,
                Collections.emptyList(), Collections.emptyList(), null, null, null, null, null, null,
                null, null, null, null, null, null, null, null);
        Job job = new Job();
        RuntimeOptions options = new RuntimeOptions();
        options.setDockerfile("FROM python:3.11");
        job.setOptions(options);

        StepVerifier.create(jobManager.createJob(this.tenant, new Project(), job))
                .verifyErrorSatisfies(e -> assertCode(e, "JOB_INVALID"));
        StepVerifier.create(jobManager.updateJob(this.tenant, job, job))
                .verifyErrorSatisfies(e -> assertCode(e, "JOB_INVALID"));
        StepVerifier.create(jobManager.checkDockerImage(job)
                        .contextWrite(ctx -> ctx.put(RuntimeBuilds.InternalLaunch.class, new RuntimeBuilds.InternalLaunch())))
                .verifyComplete();
    }
}
