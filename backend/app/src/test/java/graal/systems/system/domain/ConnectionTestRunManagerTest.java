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
import graal.systems.core.KubernetesTarget;
import graal.systems.core.Metadata;
import graal.systems.core.Tenant;
import graal.systems.system.ConnectionTestResult;
import graal.systems.system.ConnectionTestRuns;
import graal.systems.system.DataConnection;
import graal.systems.system.Infrastructure;
import graal.systems.system.Job;
import graal.systems.system.JobRun;
import graal.systems.system.Project;
import graal.systems.system.adapter.InfrastructureRepositoryAdapter;
import graal.systems.system.adapter.JobRepositoryAdapter;
import graal.systems.system.port.JobManagerInputPort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** ADR 0071, addendum du 2026-11-04 : le gestionnaire du test d'une connexion par un run éphémère. */
class ConnectionTestRunManagerTest {

    private final Tenant tenant = new Tenant();
    private final Project project = new Project();
    private JobRepositoryAdapter jobRepository;
    private InfrastructureRepositoryAdapter infrastructures;
    private JobManagerInputPort jobManager;
    private final AtomicReference<ConnectionTestRuns.Launch> launched = new AtomicReference<>();
    private final AtomicReference<JobRun> launchedRun = new AtomicReference<>();

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        this.tenant.setId("t-1");
        this.project.setId("p-1");
        this.jobRepository = mock(JobRepositoryAdapter.class);
        this.infrastructures = mock(InfrastructureRepositoryAdapter.class);
        this.jobManager = mock(JobManagerInputPort.class);
        when(this.jobManager.createRunForJob(any(), any(), any())).thenAnswer(inv -> Mono.deferContextual(ctx -> {
            this.launched.set(ctx.get(ConnectionTestRuns.Launch.class));
            JobRun run = inv.getArgument(2);
            run.setId("run-1");
            this.launchedRun.set(run);
            return Mono.just(run);
        }));
        // Revue sécurité de K4 : aucun autre test de la connexion en base ; l'arrêt du run (tué) réussit.
        when(this.jobRepository.findRunsByJobId(any(), any())).thenReturn(Flux.empty());
        // Revue K2/K4 : le verrou en base (locataire, clé) est libre.
        when(this.jobRepository.tryLockConnectionTest(any(), any())).thenReturn(Mono.just(true));
        when(this.jobManager.updateRun(any(), any(Job.class), any(JobRun.class), any(JobRun.class))).thenAnswer(inv -> Mono.just(inv.getArgument(3)));
    }

    private ConnectionTestRunManager manager(Duration timeout, String infrastructureId) {
        @SuppressWarnings("unchecked")
        ObjectProvider<JobManagerInputPort> provider = mock(ObjectProvider.class);
        when(provider.getObject()).thenReturn(this.jobManager);
        return new ConnectionTestRunManager(this.jobRepository, this.infrastructures, provider, true, timeout,
                Duration.ofMillis(10), infrastructureId, "G1", 120);
    }

    private static DataConnection connection() {
        DataConnection c = new DataConnection();
        c.setId("conn-1");
        c.setProjectId("p-1");
        c.setName("API");
        c.setType(DataConnection.HTTP);
        c.setBaseUrl("https://api.example.com");
        return c;
    }

    private static Job testJob() {
        Job job = ConnectionTestRuns.newTestJob("G1", 120);
        job.setId("job-1");
        job.setProjectId("p-1");
        return job;
    }

    private static JobRun run(String status, Map<String, Object> result) {
        JobRun run = new JobRun();
        run.setId("run-1");
        run.setStatus(status);
        run.setMetadata(new Metadata());
        run.getMetadata().set(ConnectionTestRuns.RUN_MARKER, "conn-1");
        if (result != null) {
            run.getMetadata().set(ConnectionTestRuns.RUN_RESULT, result);
        }
        return run;
    }

    @Test
    @DisplayName("le run part avec la connexion, le secret et les réglages dans le contexte ; le résultat rangé est rendu")
    void launchesThenReadsTheStoredResult() {
        when(this.jobRepository.findSystemJobsByProjectAndName(this.tenant, "p-1", ConnectionTestRuns.JOB_NAME)).thenReturn(Flux.just(testJob()));
        AtomicInteger polls = new AtomicInteger();
        when(this.jobRepository.findRunByJobIdAndRunId(this.tenant, "job-1", "run-1")).thenAnswer(inv -> Mono.just(
                polls.incrementAndGet() < 3 ? run("running", null) : run("complete", Map.of("ok", true, "status", 200, "server", "nginx", "latency_ms", 37))));

        ConnectionTestResult result = manager(Duration.ofSeconds(5), "infra-1").test(this.tenant, this.project, connection(), "jeton").block();

        assertThat(result.isOk()).isTrue();
        assertThat(result.getMessage()).isEqualTo("HTTP 200");
        assertThat(result.getServer()).isEqualTo("nginx");
        assertThat(result.getLatencyMs()).isEqualTo(37);
        assertThat(this.launched.get().secret()).isEqualTo("jeton");
        assertThat(this.launched.get().connection().getId()).isEqualTo("conn-1");
        assertThat(this.launched.get().instanceType()).isEqualTo("G1");
        assertThat(this.launchedRun.get().getInfrastructureId()).isEqualTo("infra-1");
        assertThat(this.launchedRun.get().getMetadata().any()).containsEntry(ConnectionTestRuns.RUN_MARKER, "conn-1");
        verify(this.jobManager, never()).createJob(any(), any(), any());
    }

    @Test
    @DisplayName("délai dépassé : ok=false, message fixe qui donne le délai, sans erreur")
    void timesOut() {
        when(this.jobRepository.findSystemJobsByProjectAndName(any(), any(), any())).thenReturn(Flux.just(testJob()));
        when(this.jobRepository.findRunByJobIdAndRunId(any(), any(), any())).thenAnswer(inv -> Mono.just(run("running", null)));

        ConnectionTestResult result = manager(Duration.ofMillis(200), "infra-1").test(this.tenant, this.project, connection(), null).block();

        assertThat(result.isOk()).isFalse();
        assertThat(result.getMessage()).startsWith("connection test timed out");
    }

    @Test
    @DisplayName("run fini sans ligne GRAAL_PROBE : ok=false, message fixe")
    void endsWithoutResult() {
        when(this.jobRepository.findSystemJobsByProjectAndName(any(), any(), any())).thenReturn(Flux.just(testJob()));
        when(this.jobRepository.findRunByJobIdAndRunId(any(), any(), any())).thenAnswer(inv -> Mono.just(run("failed", null)));

        ConnectionTestResult result = manager(Duration.ofSeconds(5), "infra-1").test(this.tenant, this.project, connection(), null).block();

        assertThat(result.isOk()).isFalse();
        assertThat(result.getMessage()).contains("failed").contains("without a result");
    }

    @Test
    @DisplayName("premier test du projet : le job system du test est créé par le chemin ordinaire")
    void createsTheTestJobOnce() {
        when(this.jobRepository.findSystemJobsByProjectAndName(any(), any(), any())).thenReturn(Flux.empty());
        AtomicReference<Job> created = new AtomicReference<>();
        when(this.jobManager.createJob(eq(this.tenant), eq(this.project), any())).thenAnswer(inv -> {
            Job job = inv.getArgument(2);
            job.setId("job-1");
            job.setProjectId("p-1");
            created.set(job);
            return Mono.just(job);
        });
        when(this.jobRepository.findRunByJobIdAndRunId(any(), any(), any())).thenAnswer(inv -> Mono.just(run("complete", Map.of("status", 401))));

        ConnectionTestResult result = manager(Duration.ofSeconds(5), "infra-1").test(this.tenant, this.project, connection(), "x").block();

        assertThat(result.getMessage()).isEqualTo("HTTP 401: authentication refused");
        assertThat(ConnectionTestRuns.isTestJob(created.get())).isTrue();
        assertThat(created.get().getTimeoutSeconds()).isEqualTo(120L);
    }

    private static Infrastructure infrastructure(String id, String type, boolean trusted, Instant created) {
        Infrastructure i = new Infrastructure();
        i.setId(id);
        i.setType(type);
        i.setTrusted(trusted);
        i.setCreated(created);
        i.setTarget(new KubernetesTarget());
        return i;
    }

    @Test
    @DisplayName("infrastructure : la réglée, sinon une fiable et Kubernetes, les globales d'abord ; aucune → 501")
    void infrastructureChoice() {
        Infrastructure untrustedGlobal = infrastructure("a-untrusted", "kubernetes", false, Instant.EPOCH);
        Infrastructure privateOne = infrastructure("b-private", "private", true, Instant.EPOCH);
        Infrastructure global = infrastructure("c-global", "kubernetes", true, Instant.EPOCH.plusSeconds(10));
        Infrastructure restricted = infrastructure("d-restricted", "kubernetes", true, Instant.EPOCH);
        restricted.setAllowedInstanceTypes(List.of("Autre"));
        when(this.infrastructures.findInfrastructures(this.tenant)).thenReturn(Flux.just(untrustedGlobal, privateOne, restricted, global));

        assertThat(manager(Duration.ofSeconds(1), "").infrastructure(this.tenant).block()).isEqualTo("c-global");
        assertThat(manager(Duration.ofSeconds(1), "fixe").infrastructure(this.tenant).block()).isEqualTo("fixe");

        when(this.infrastructures.findInfrastructures(this.tenant)).thenReturn(Flux.just(untrustedGlobal));
        assertThatThrownBy(() -> manager(Duration.ofSeconds(1), "").infrastructure(this.tenant).block())
                .isInstanceOf(FeatureDisabledException.class).hasMessageContaining(ConnectionTestRunManager.NO_INFRASTRUCTURE);
    }

    @Test
    @DisplayName("ADR 0114, K4 : une connexion kerbérisée attend son propre délai ; infrastructure_id de l'appelant l'emporte")
    void kerberizedTestHasItsOwnTimeoutAndTheCallersInfrastructure() {
        when(this.jobRepository.findSystemJobsByProjectAndName(this.tenant, "p-1", ConnectionTestRuns.JOB_NAME)).thenReturn(Flux.just(testJob()));
        when(this.jobRepository.findRunByJobIdAndRunId(this.tenant, "job-1", "run-1")).thenReturn(Mono.just(run("running", null)));
        DataConnection hdfs = new DataConnection();
        hdfs.setId("conn-1");
        hdfs.setProjectId("p-1");
        hdfs.setType(DataConnection.HDFS);
        hdfs.setKerberosPrincipal("svc@EXAMPLE.COM");
        ConnectionTestRunManager manager = manager(Duration.ofMillis(50), "fixe");
        manager.setKerberosTimeout(Duration.ofMillis(300));

        long start = System.nanoTime();
        ConnectionTestResult result = manager.test(this.tenant, this.project, hdfs, "S0VZVEFC", "infra-de-l-appelant").block(Duration.ofSeconds(5));
        long elapsed = (System.nanoTime() - start) / 1_000_000;
        assertThat(result.isOk()).isFalse();
        assertThat(result.getMessage()).contains("did not finish within 0 s");
        assertThat(elapsed).as("le délai Kerberos (300 ms), pas celui du http (50 ms)").isGreaterThanOrEqualTo(250);
        assertThat(this.launchedRun.get().getInfrastructureId()).isEqualTo("infra-de-l-appelant");
        assertThat(this.launched.get().secret()).isEqualTo("S0VZVEFC");
        verify(this.infrastructures, never()).findInfrastructures(any());

        assertThatThrownBy(() -> manager.setKerberosTimeout(Duration.ZERO))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("GRAAL_CONNECTIONS_TEST_IN_RUN_KERBEROS_TIMEOUT");
    }

    @Test
    @DisplayName("2026-11-26 : le statut terminal arrive AVEC le résultat (EventManager#statusOf) — un terminal sans résultat conclut aussitôt, sans délai de grâce")
    void aTerminalStatusWithoutResultEndsAtOnce() {
        when(this.jobRepository.findSystemJobsByProjectAndName(this.tenant, "p-1", ConnectionTestRuns.JOB_NAME)).thenReturn(Flux.just(testJob()));
        when(this.jobRepository.findRunByJobIdAndRunId(this.tenant, "job-1", "run-1"))
                .thenReturn(Mono.just(run("failed", Map.of("probe", "kerberos", "kerberos_reason", "KERBEROS_KEYTAB_NO_KEY"))));
        ConnectionTestRunManager manager = manager(Duration.ofSeconds(3), "fixe");

        ConnectionTestResult result = manager.test(this.tenant, this.project, connection(), null).block(Duration.ofSeconds(5));
        assertThat(result.getMessage()).startsWith("Kerberos ticket not obtained (KERBEROS_KEYTAB_NO_KEY)");

        when(this.jobRepository.findRunByJobIdAndRunId(this.tenant, "job-1", "run-1")).thenReturn(Mono.just(run("failed", null)));
        long start = System.nanoTime();
        assertThat(manager.test(this.tenant, this.project, connection(), null).block(Duration.ofSeconds(5)).getMessage())
                .contains("without a result");
        assertThat((System.nanoTime() - start) / 1_000_000).as("plus d'attente de 5 s après un statut terminal").isLessThan(2_000);
    }

    @SuppressWarnings("unchecked")
    private graal.systems.system.adapter.JobSchedulerAdapter scheduler(ConnectionTestRunManager manager) {
        graal.systems.system.adapter.JobSchedulerAdapter scheduler = mock(graal.systems.system.adapter.JobSchedulerAdapter.class);
        when(scheduler.cleanForRun(any(), any(), any())).thenReturn(Mono.empty());
        ObjectProvider<graal.systems.system.adapter.JobSchedulerAdapter> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(scheduler);
        manager.setSchedulers(provider);
        return scheduler;
    }

    @Test
    @DisplayName("revue K4 : résultat lu → les objets du run fini sont supprimés (son Secret part avec le Job), sous l'identité SYSTÈME, sans le tuer")
    void aFinishedTestRunIsRemovedOnceItsResultIsRead() {
        when(this.jobRepository.findSystemJobsByProjectAndName(any(), any(), any())).thenReturn(Flux.just(testJob()));
        when(this.jobRepository.findRunByJobIdAndRunId(any(), any(), any())).thenAnswer(inv -> Mono.just(run("complete", Map.of("status", 200))));
        ConnectionTestRunManager manager = manager(Duration.ofSeconds(5), "infra-1");
        graal.systems.system.adapter.JobSchedulerAdapter scheduler = scheduler(manager);
        AtomicReference<Object> who = new AtomicReference<>();
        when(scheduler.cleanForRun(any(), any(), any())).thenReturn(org.springframework.security.core.context.ReactiveSecurityContextHolder.getContext()
                .doOnNext(c -> who.set(c.getAuthentication())).then());

        assertThat(manager.test(this.tenant, this.project, connection(), "x").block(Duration.ofSeconds(5)).getMessage()).isEqualTo("HTTP 200");

        verify(scheduler, org.mockito.Mockito.timeout(2_000)).cleanForRun(eq(this.tenant), org.mockito.ArgumentMatchers.argThat(j -> "job-1".equals(j.getId())),
                org.mockito.ArgumentMatchers.argThat(r -> "run-1".equals(r.getId())));
        // Le ménage est DÉTACHÉ de la réponse : l'appel à cleanForRun (vérifié ci-dessus) précède l'abonnement au Mono rendu,
        // qui lit le contexte de sécurité. Rouge en CI Tekton le 2026-11-26 (graal-api-kmjtq : « identité système du
        // locataire », who encore nul) — on attend l'abonnement, borné à 2 s, au lieu de le supposer fait.
        long fin = System.nanoTime() + Duration.ofSeconds(2).toNanos();
        while (who.get() == null && System.nanoTime() < fin) {
            java.util.concurrent.locks.LockSupport.parkNanos(10_000_000L);
        }
        assertThat(graal.systems.core.SystemAuthentications.isSystem(who.get())).as("identité système du locataire").isTrue();
        verify(this.jobManager, never()).updateRun(any(), any(Job.class), any(JobRun.class), any(JobRun.class));
    }

    @Test
    @DisplayName("revue K4 : attente expirée → le run encore en cours est TUÉ (statut killed, ménage), pas laissé jusqu'à son échéance")
    void aTestRunStillRunningWhenTheWaitExpiresIsKilled() {
        when(this.jobRepository.findSystemJobsByProjectAndName(any(), any(), any())).thenReturn(Flux.just(testJob()));
        when(this.jobRepository.findRunByJobIdAndRunId(any(), any(), any())).thenAnswer(inv -> Mono.just(run("running", null)));
        ConnectionTestRunManager manager = manager(Duration.ofMillis(200), "infra-1");
        graal.systems.system.adapter.JobSchedulerAdapter scheduler = scheduler(manager);

        assertThat(manager.test(this.tenant, this.project, connection(), null).block(Duration.ofSeconds(5)).getMessage())
                .startsWith("connection test timed out");

        verify(this.jobManager, org.mockito.Mockito.timeout(2_000)).updateRun(eq(this.tenant), any(Job.class),
                org.mockito.ArgumentMatchers.argThat(old -> "running".equals(old.getStatus())),
                org.mockito.ArgumentMatchers.argThat(next -> "killed".equals(next.getStatus()) && "run-1".equals(next.getId())));
        verify(scheduler, never()).cleanForRun(any(), any(), any());
    }

    @Test
    @DisplayName("revue K4 : l'appelant part avant la fin (annulation) → le run est tué quand même")
    void aCancelledWaitStillKillsTheRun() {
        when(this.jobRepository.findSystemJobsByProjectAndName(any(), any(), any())).thenReturn(Flux.just(testJob()));
        when(this.jobRepository.findRunByJobIdAndRunId(any(), any(), any())).thenAnswer(inv -> Mono.just(run("running", null)));
        ConnectionTestRunManager manager = manager(Duration.ofSeconds(30), "infra-1");
        scheduler(manager);

        reactor.core.Disposable waiting = manager.test(this.tenant, this.project, connection(), null).subscribe();
        verify(this.jobRepository, org.mockito.Mockito.timeout(2_000).atLeastOnce()).findRunByJobIdAndRunId(any(), any(), any());
        waiting.dispose();

        verify(this.jobManager, org.mockito.Mockito.timeout(2_000)).updateRun(eq(this.tenant), any(Job.class), any(JobRun.class),
                org.mockito.ArgumentMatchers.argThat(next -> "killed".equals(next.getStatus())));
        // La place est rendue : un nouveau test de la connexion part.
        when(this.jobRepository.findRunByJobIdAndRunId(any(), any(), any())).thenAnswer(inv -> Mono.just(run("complete", Map.of("status", 200))));
        assertThat(manager.test(this.tenant, this.project, connection(), null).block(Duration.ofSeconds(5)).getMessage()).isEqualTo("HTTP 200");
    }

    @Test
    @DisplayName("revue K4 : un seul test en vol par connexion — un second rend 429 CONNECTION_TEST_IN_PROGRESS (mémoire, puis base) ; une autre connexion passe")
    void oneTestInFlightPerConnection() {
        when(this.jobRepository.findSystemJobsByProjectAndName(any(), any(), any())).thenReturn(Flux.just(testJob()));
        reactor.core.publisher.Sinks.One<JobRun> release = reactor.core.publisher.Sinks.one();
        when(this.jobRepository.findRunByJobIdAndRunId(any(), any(), any())).thenAnswer(inv -> release.asMono());
        ConnectionTestRunManager manager = manager(Duration.ofSeconds(30), "infra-1");
        scheduler(manager);

        reactor.core.Disposable first = manager.test(this.tenant, this.project, connection(), null).subscribe();
        verify(this.jobManager, org.mockito.Mockito.timeout(2_000)).createRunForJob(any(), any(), any());
        assertThatThrownBy(() -> manager.test(this.tenant, this.project, connection(), null).block(Duration.ofSeconds(5)))
                .isInstanceOf(graal.systems.core.TooManyRequestsException.class)
                .satisfies(e -> {
                    assertThat(((graal.systems.core.TooManyRequestsException) e).getError().getCode()).isEqualTo("CONNECTION_TEST_IN_PROGRESS");
                    assertThat(((graal.systems.core.TooManyRequestsException) e).getRetryAfterSeconds()).isEqualTo(30);
                    assertThat(e.getMessage()).contains("conn-1");
                });
        verify(this.jobManager, org.mockito.Mockito.times(1)).createRunForJob(any(), any(), any());
        first.dispose();

        // Une autre réplique a lancé le test : le run de la connexion, non terminé et récent, est en base.
        JobRun running = run("running", null);
        running.setCreated(Instant.now().minusSeconds(10));
        JobRun stale = run("pending", null);
        stale.setCreated(Instant.now().minusSeconds(3_600));
        JobRun other = run("running", null);
        other.getMetadata().set(ConnectionTestRuns.RUN_MARKER, "conn-2");
        when(this.jobRepository.findRunsByJobId(any(), any())).thenReturn(Flux.just(stale, other, running));
        ConnectionTestRunManager elsewhere = manager(Duration.ofSeconds(30), "infra-1");
        assertThatThrownBy(() -> elsewhere.test(this.tenant, this.project, connection(), null).block(Duration.ofSeconds(5)))
                .isInstanceOf(graal.systems.core.TooManyRequestsException.class);
        verify(this.jobManager, org.mockito.Mockito.times(1)).createRunForJob(any(), any(), any());

        // Seuls un reste (plus vieux que l'échéance du job) et le test d'une AUTRE connexion : le test part.
        when(this.jobRepository.findRunsByJobId(any(), any())).thenReturn(Flux.just(stale, other));
        when(this.jobRepository.findRunByJobIdAndRunId(any(), any(), any())).thenAnswer(inv -> Mono.just(run("complete", Map.of("status", 200))));
        assertThat(elsewhere.test(this.tenant, this.project, connection(), null).block(Duration.ofSeconds(5)).getMessage()).isEqualTo("HTTP 200");
    }

    private static DataConnection withIdentity(String id, String identity) {
        DataConnection c = connection();
        c.setId(id);
        c.setKerberosIdentityId(identity);
        return c;
    }

    @Test
    @DisplayName("revue K2/K4 (mineur 1) : la clé est l'IDENTITÉ Kerberos — deux connexions de la même identité ne testent pas ensemble (mémoire puis base), une autre identité passe")
    void oneTestInFlightPerKerberosIdentity() {
        when(this.jobRepository.findSystemJobsByProjectAndName(any(), any(), any())).thenReturn(Flux.just(testJob()));
        reactor.core.publisher.Sinks.One<JobRun> release = reactor.core.publisher.Sinks.one();
        when(this.jobRepository.findRunByJobIdAndRunId(any(), any(), any())).thenAnswer(inv -> release.asMono());
        ConnectionTestRunManager manager = manager(Duration.ofSeconds(30), "infra-1");
        scheduler(manager);

        reactor.core.Disposable first = manager.test(this.tenant, this.project, withIdentity("conn-a", "ki-1"), null).subscribe();
        verify(this.jobManager, org.mockito.Mockito.timeout(2_000)).createRunForJob(any(), any(), any());
        assertThat(this.launchedRun.get().getMetadata().any()).containsEntry(ConnectionTestRuns.RUN_LOCK, "kerberos-identity:ki-1");
        assertThatThrownBy(() -> manager.test(this.tenant, this.project, withIdentity("conn-b", "ki-1"), null).block(Duration.ofSeconds(5)))
                .isInstanceOf(graal.systems.core.TooManyRequestsException.class);
        first.dispose();

        // Une autre réplique : le run d'une AUTRE connexion de la même identité est en base, non terminé.
        JobRun running = run("running", null);
        running.getMetadata().set(ConnectionTestRuns.RUN_MARKER, "conn-a");
        running.getMetadata().set(ConnectionTestRuns.RUN_LOCK, "kerberos-identity:ki-1");
        running.setCreated(Instant.now().minusSeconds(5));
        when(this.jobRepository.findRunsByJobId(any(), any())).thenReturn(Flux.just(running));
        ConnectionTestRunManager elsewhere = manager(Duration.ofSeconds(30), "infra-1");
        assertThatThrownBy(() -> elsewhere.test(this.tenant, this.project, withIdentity("conn-b", "ki-1"), null).block(Duration.ofSeconds(5)))
                .isInstanceOf(graal.systems.core.TooManyRequestsException.class);
        // Une autre identité : le test part.
        when(this.jobRepository.findRunByJobIdAndRunId(any(), any(), any())).thenAnswer(inv -> Mono.just(run("complete", Map.of("status", 200))));
        assertThat(elsewhere.test(this.tenant, this.project, withIdentity("conn-c", "ki-2"), null).block(Duration.ofSeconds(5)).getMessage()).isEqualTo("HTTP 200");
        verify(this.jobRepository).tryLockConnectionTest(this.tenant, "kerberos-identity:ki-2");
    }

    @Test
    @DisplayName("revue K2/K4 (mineur 1) : verrou en base tenu par une autre réplique (création en cours, pas encore validée) → 429, aucun run créé")
    void aLockHeldByAnotherReplicaRefusesBeforeAnyRun() {
        when(this.jobRepository.findSystemJobsByProjectAndName(any(), any(), any())).thenReturn(Flux.just(testJob()));
        when(this.jobRepository.tryLockConnectionTest(any(), any())).thenReturn(Mono.just(false));
        ConnectionTestRunManager manager = manager(Duration.ofSeconds(30), "infra-1");

        assertThatThrownBy(() -> manager.test(this.tenant, this.project, connection(), null).block(Duration.ofSeconds(5)))
                .isInstanceOf(graal.systems.core.TooManyRequestsException.class)
                .hasMessageContaining("conn-1");
        verify(this.jobRepository).tryLockConnectionTest(this.tenant, "connection:conn-1");
        verify(this.jobManager, never()).createRunForJob(any(), any(), any());
    }

    @Test
    @DisplayName("revue K2/K4 (mineur 1) : l'appelant part PENDANT createRunForJob → la création va à son terme et le run créé est tué aussitôt")
    void aCallerGoneDuringTheCreationStillStopsTheRun() {
        when(this.jobRepository.findSystemJobsByProjectAndName(any(), any(), any())).thenReturn(Flux.just(testJob()));
        when(this.jobRepository.findRunByJobIdAndRunId(any(), any(), any())).thenAnswer(inv -> Mono.just(run("running", null)));
        reactor.core.publisher.Sinks.One<String> scheduled = reactor.core.publisher.Sinks.one();
        java.util.concurrent.atomic.AtomicBoolean cancelled = new java.util.concurrent.atomic.AtomicBoolean();
        when(this.jobManager.createRunForJob(any(), any(), any())).thenAnswer(inv -> scheduled.asMono().map(id -> {
            JobRun run = inv.getArgument(2);
            run.setId(id);
            return run;
        }).doOnCancel(() -> cancelled.set(true)));
        ConnectionTestRunManager manager = manager(Duration.ofSeconds(30), "infra-1");
        scheduler(manager);

        reactor.core.Disposable waiting = manager.test(this.tenant, this.project, connection(), null).subscribe();
        verify(this.jobManager, org.mockito.Mockito.timeout(2_000)).createRunForJob(any(), any(), any());
        waiting.dispose();
        verify(this.jobManager, org.mockito.Mockito.after(200).never()).updateRun(any(), any(Job.class), any(JobRun.class), any(JobRun.class));

        // L'ordonnanceur rend le run APRÈS le départ de l'appelant : il n'est pas annulé, et il est arrêté.
        scheduled.tryEmitValue("run-1");
        assertThat(cancelled).as("la création n'est pas annulée par l'appelant").isFalse();
        verify(this.jobManager, org.mockito.Mockito.timeout(2_000)).updateRun(eq(this.tenant), any(Job.class), any(JobRun.class),
                org.mockito.ArgumentMatchers.argThat(next -> "killed".equals(next.getStatus()) && "run-1".equals(next.getId())));
    }

    @Test
    @DisplayName("un délai nul ou négatif arrête le démarrage en nommant la variable")
    void refusesAZeroTimeout() {
        assertThatThrownBy(() -> manager(Duration.ZERO, ""))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("GRAAL_CONNECTIONS_TEST_IN_RUN_TIMEOUT");
    }
}
