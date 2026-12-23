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

/** ADR 0071, addendum of 2026-11-04: the manager of a connection test through an ephemeral run. */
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
        // Security review of K4: no other test of the connection in the database; stopping the run (killed) succeeds.
        when(this.jobRepository.findRunsByJobId(any(), any())).thenReturn(Flux.empty());
        // K2/K4 review: the database lock (tenant, key) is free.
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
    @DisplayName("the run starts with the connection, the secret and the settings in the context; the stored result is returned")
    void launchesThenReadsTheStoredResult() {
        when(this.jobRepository.findSystemJobsByProjectAndName(this.tenant, "p-1", ConnectionTestRuns.JOB_NAME)).thenReturn(Flux.just(testJob()));
        AtomicInteger polls = new AtomicInteger();
        when(this.jobRepository.findRunByJobIdAndRunId(this.tenant, "job-1", "run-1")).thenAnswer(inv -> Mono.just(
                polls.incrementAndGet() < 3 ? run("running", null) : run("complete", Map.of("ok", true, "status", 200, "server", "nginx", "latency_ms", 37))));

        ConnectionTestResult result = manager(Duration.ofSeconds(5), "infra-1").test(this.tenant, this.project, connection(), "token").block();

        assertThat(result.isOk()).isTrue();
        assertThat(result.getMessage()).isEqualTo("HTTP 200");
        assertThat(result.getServer()).isEqualTo("nginx");
        assertThat(result.getLatencyMs()).isEqualTo(37);
        assertThat(this.launched.get().secret()).isEqualTo("token");
        assertThat(this.launched.get().connection().getId()).isEqualTo("conn-1");
        assertThat(this.launched.get().instanceType()).isEqualTo("G1");
        assertThat(this.launchedRun.get().getInfrastructureId()).isEqualTo("infra-1");
        assertThat(this.launchedRun.get().getMetadata().any()).containsEntry(ConnectionTestRuns.RUN_MARKER, "conn-1");
        verify(this.jobManager, never()).createJob(any(), any(), any());
    }

    @Test
    @DisplayName("timeout exceeded: ok=false, fixed message that gives the timeout, no error")
    void timesOut() {
        when(this.jobRepository.findSystemJobsByProjectAndName(any(), any(), any())).thenReturn(Flux.just(testJob()));
        when(this.jobRepository.findRunByJobIdAndRunId(any(), any(), any())).thenAnswer(inv -> Mono.just(run("running", null)));

        ConnectionTestResult result = manager(Duration.ofMillis(200), "infra-1").test(this.tenant, this.project, connection(), null).block();

        assertThat(result.isOk()).isFalse();
        assertThat(result.getMessage()).startsWith("connection test timed out");
    }

    @Test
    @DisplayName("run finished without a GRAAL_PROBE line: ok=false, fixed message")
    void endsWithoutResult() {
        when(this.jobRepository.findSystemJobsByProjectAndName(any(), any(), any())).thenReturn(Flux.just(testJob()));
        when(this.jobRepository.findRunByJobIdAndRunId(any(), any(), any())).thenAnswer(inv -> Mono.just(run("failed", null)));

        ConnectionTestResult result = manager(Duration.ofSeconds(5), "infra-1").test(this.tenant, this.project, connection(), null).block();

        assertThat(result.isOk()).isFalse();
        assertThat(result.getMessage()).contains("failed").contains("without a result");
    }

    @Test
    @DisplayName("first test of the project: the test's system job is created through the ordinary path")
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
    @DisplayName("infrastructure: the configured one, otherwise a trusted Kubernetes one, global ones first; none → 501")
    void infrastructureChoice() {
        Infrastructure untrustedGlobal = infrastructure("a-untrusted", "kubernetes", false, Instant.EPOCH);
        Infrastructure privateOne = infrastructure("b-private", "private", true, Instant.EPOCH);
        Infrastructure global = infrastructure("c-global", "kubernetes", true, Instant.EPOCH.plusSeconds(10));
        Infrastructure restricted = infrastructure("d-restricted", "kubernetes", true, Instant.EPOCH);
        restricted.setAllowedInstanceTypes(List.of("Other"));
        when(this.infrastructures.findInfrastructures(this.tenant)).thenReturn(Flux.just(untrustedGlobal, privateOne, restricted, global));

        assertThat(manager(Duration.ofSeconds(1), "").infrastructure(this.tenant).block()).isEqualTo("c-global");
        assertThat(manager(Duration.ofSeconds(1), "fixed").infrastructure(this.tenant).block()).isEqualTo("fixed");

        when(this.infrastructures.findInfrastructures(this.tenant)).thenReturn(Flux.just(untrustedGlobal));
        assertThatThrownBy(() -> manager(Duration.ofSeconds(1), "").infrastructure(this.tenant).block())
                .isInstanceOf(FeatureDisabledException.class).hasMessageContaining(ConnectionTestRunManager.NO_INFRASTRUCTURE);
    }

    @Test
    @DisplayName("ADR 0114, K4: a kerberized connection waits for its own timeout; the caller's infrastructure_id takes precedence")
    void kerberizedTestHasItsOwnTimeoutAndTheCallersInfrastructure() {
        when(this.jobRepository.findSystemJobsByProjectAndName(this.tenant, "p-1", ConnectionTestRuns.JOB_NAME)).thenReturn(Flux.just(testJob()));
        when(this.jobRepository.findRunByJobIdAndRunId(this.tenant, "job-1", "run-1")).thenReturn(Mono.just(run("running", null)));
        DataConnection hdfs = new DataConnection();
        hdfs.setId("conn-1");
        hdfs.setProjectId("p-1");
        hdfs.setType(DataConnection.HDFS);
        hdfs.setKerberosPrincipal("svc@EXAMPLE.COM");
        ConnectionTestRunManager manager = manager(Duration.ofMillis(50), "fixed");
        manager.setKerberosTimeout(Duration.ofMillis(300));

        long start = System.nanoTime();
        ConnectionTestResult result = manager.test(this.tenant, this.project, hdfs, "S0VZVEFC", "caller-infra").block(Duration.ofSeconds(5));
        long elapsed = (System.nanoTime() - start) / 1_000_000;
        assertThat(result.isOk()).isFalse();
        assertThat(result.getMessage()).contains("did not finish within 0 s");
        assertThat(elapsed).as("the Kerberos timeout (300 ms), not the http one (50 ms)").isGreaterThanOrEqualTo(250);
        assertThat(this.launchedRun.get().getInfrastructureId()).isEqualTo("caller-infra");
        assertThat(this.launched.get().secret()).isEqualTo("S0VZVEFC");
        verify(this.infrastructures, never()).findInfrastructures(any());

        assertThatThrownBy(() -> manager.setKerberosTimeout(Duration.ZERO))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("GRAAL_CONNECTIONS_TEST_IN_RUN_KERBEROS_TIMEOUT");
    }

    @Test
    @DisplayName("2026-11-26: the terminal status arrives WITH the result (EventManager#statusOf) — a terminal status without a result concludes at once, with no grace period")
    void aTerminalStatusWithoutResultEndsAtOnce() {
        when(this.jobRepository.findSystemJobsByProjectAndName(this.tenant, "p-1", ConnectionTestRuns.JOB_NAME)).thenReturn(Flux.just(testJob()));
        when(this.jobRepository.findRunByJobIdAndRunId(this.tenant, "job-1", "run-1"))
                .thenReturn(Mono.just(run("failed", Map.of("probe", "kerberos", "kerberos_reason", "KERBEROS_KEYTAB_NO_KEY"))));
        ConnectionTestRunManager manager = manager(Duration.ofSeconds(3), "fixed");

        ConnectionTestResult result = manager.test(this.tenant, this.project, connection(), null).block(Duration.ofSeconds(5));
        assertThat(result.getMessage()).startsWith("Kerberos ticket not obtained (KERBEROS_KEYTAB_NO_KEY)");

        when(this.jobRepository.findRunByJobIdAndRunId(this.tenant, "job-1", "run-1")).thenReturn(Mono.just(run("failed", null)));
        long start = System.nanoTime();
        assertThat(manager.test(this.tenant, this.project, connection(), null).block(Duration.ofSeconds(5)).getMessage())
                .contains("without a result");
        assertThat((System.nanoTime() - start) / 1_000_000).as("no more 5 s wait after a terminal status").isLessThan(2_000);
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
    @DisplayName("K4 review: result read → the finished run's objects are deleted (its Secret goes with the Job), under the SYSTEM identity, without killing it")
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
        // Cleanup is DETACHED from the response: the call to cleanForRun (checked above) precedes the subscription to the
        // returned Mono, which reads the security context. Red in Tekton CI on 2026-11-26 (graal-api-kmjtq: "system
        // identity of the tenant", who still null) — we wait for the subscription, bounded to 2 s, instead of assuming
        // it done.
        long end = System.nanoTime() + Duration.ofSeconds(2).toNanos();
        while (who.get() == null && System.nanoTime() < end) {
            java.util.concurrent.locks.LockSupport.parkNanos(10_000_000L);
        }
        assertThat(graal.systems.core.SystemAuthentications.isSystem(who.get())).as("tenant system identity").isTrue();
        verify(this.jobManager, never()).updateRun(any(), any(Job.class), any(JobRun.class), any(JobRun.class));
    }

    @Test
    @DisplayName("K4 review: wait expired → the run still in progress is KILLED (status killed, cleanup), not left until its deadline")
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
    @DisplayName("K4 review: the caller leaves before the end (cancellation) → the run is killed anyway")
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
        // The slot is released: a new test of the connection starts.
        when(this.jobRepository.findRunByJobIdAndRunId(any(), any(), any())).thenAnswer(inv -> Mono.just(run("complete", Map.of("status", 200))));
        assertThat(manager.test(this.tenant, this.project, connection(), null).block(Duration.ofSeconds(5)).getMessage()).isEqualTo("HTTP 200");
    }

    @Test
    @DisplayName("K4 review: a single test in flight per connection — a second one returns 429 CONNECTION_TEST_IN_PROGRESS (memory, then database); another connection passes")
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

        // Another replica launched the test: the connection's run, unfinished and recent, is in the database.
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

        // Only a leftover (older than the job's deadline) and the test of ANOTHER connection: the test starts.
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
    @DisplayName("K2/K4 review (minor 1): the key is the Kerberos IDENTITY — two connections with the same identity do not test together (memory then database), another identity passes")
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

        // Another replica: the run of ANOTHER connection of the same identity is in the database, unfinished.
        JobRun running = run("running", null);
        running.getMetadata().set(ConnectionTestRuns.RUN_MARKER, "conn-a");
        running.getMetadata().set(ConnectionTestRuns.RUN_LOCK, "kerberos-identity:ki-1");
        running.setCreated(Instant.now().minusSeconds(5));
        when(this.jobRepository.findRunsByJobId(any(), any())).thenReturn(Flux.just(running));
        ConnectionTestRunManager elsewhere = manager(Duration.ofSeconds(30), "infra-1");
        assertThatThrownBy(() -> elsewhere.test(this.tenant, this.project, withIdentity("conn-b", "ki-1"), null).block(Duration.ofSeconds(5)))
                .isInstanceOf(graal.systems.core.TooManyRequestsException.class);
        // Another identity: the test starts.
        when(this.jobRepository.findRunByJobIdAndRunId(any(), any(), any())).thenAnswer(inv -> Mono.just(run("complete", Map.of("status", 200))));
        assertThat(elsewhere.test(this.tenant, this.project, withIdentity("conn-c", "ki-2"), null).block(Duration.ofSeconds(5)).getMessage()).isEqualTo("HTTP 200");
        verify(this.jobRepository).tryLockConnectionTest(this.tenant, "kerberos-identity:ki-2");
    }

    @Test
    @DisplayName("K2/K4 review (minor 1): database lock held by another replica (creation in progress, not yet committed) → 429, no run created")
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
    @DisplayName("K2/K4 review (minor 1): the caller leaves DURING createRunForJob → the creation completes and the created run is killed immediately")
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

        // The scheduler returns the run AFTER the caller has left: it is not cancelled, and it is stopped.
        scheduled.tryEmitValue("run-1");
        assertThat(cancelled).as("the creation is not canceled by the caller").isFalse();
        verify(this.jobManager, org.mockito.Mockito.timeout(2_000)).updateRun(eq(this.tenant), any(Job.class), any(JobRun.class),
                org.mockito.ArgumentMatchers.argThat(next -> "killed".equals(next.getStatus()) && "run-1".equals(next.getId())));
    }

    @Test
    @DisplayName("a zero or negative timeout stops startup, naming the variable")
    void refusesAZeroTimeout() {
        assertThatThrownBy(() -> manager(Duration.ZERO, ""))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("GRAAL_CONNECTIONS_TEST_IN_RUN_TIMEOUT");
    }
}
