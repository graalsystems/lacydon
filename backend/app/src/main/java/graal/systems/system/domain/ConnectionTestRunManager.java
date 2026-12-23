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
import graal.systems.system.RunStatuses;
import graal.systems.system.adapter.InfrastructureRepositoryAdapter;
import graal.systems.system.adapter.JobRepositoryAdapter;
import graal.systems.system.port.ConnectionTestRunInputPort;
import graal.systems.system.port.JobManagerInputPort;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.Comparator;

/**
 * The test of an {@code http} connection by an EPHEMERAL run in {@code graal-run} (ADR 0071, addendum of
 * 2026-11-04): graal-api keeps zero generic Internet egress, the run reaches the connection's single
 * destination through the FQDN CiliumNetworkPolicy of its run ({@link graal.systems.system.RunConnections}).
 *
 * <ol>
 *   <li>The project's test {@code system} job ({@link ConnectionTestRuns#JOB_NAME}, outside the lists) is
 *       found, or created once through the ordinary path ({@code JobManager.createJob}: job quota).</li>
 *   <li>The run leaves through the ordinary path ({@code createRunForJob}: {@code /infrastructure/read},
 *       {@code /run/create}, run quotas, egress), with {@link ConnectionTestRuns.Launch} in the Reactor
 *       context: {@code JobManager} replaces the job with its canonical form (only the tested connection is
 *       cited), the scheduler renders the probe's {@code run.sh} and puts the secret into the run
 *       Secret.</li>
 *   <li>graal-api waits at most {@code timeout} for the run to store its result (read back from the
 *   database,
 *       whichever replica observes the run), then returns a {@link ConnectionTestResult} with a FIXED
 *       message. Timeout exceeded: {@code ok=false}.</li>
 *   <li>Security review of K4 (2026-11-25): once the wait is over (result, timeout, error or caller gone),
 *   the
 *       run is STOPPED, detached from the response — finished, its objects are deleted (the Job, and with
 *       it, through {@code ownerReference}, the run Secret that carries the keytab or the probe secret);
 *       still running, it is killed ({@code killed}). Only one test in flight per connection: a second one
 *       returns 429 {@code CONNECTION_TEST_IN_PROGRESS} (in memory on the replica, and in the database: an
 *       unfinished test run of the connection, younger than the job deadline).</li>
 *   <li>Security review of K2/K4 (2026-11-25, minor 1): the lock key is the Kerberos IDENTITY the connection
 *       designates, otherwise the connection ({@link ConnectionTestRuns#lockKey}, put into the run
 *       metadata); the database check and the run creation fit in ONE transaction under
 *       {@code pg_try_advisory_xact_lock} (tenant, key): another replica testing at the same time finds the
 *       lock taken (429), or, after the commit, the run. Creation can no longer be canceled by the caller:
 *       once gone, it runs to completion, and the run stop is PLUGGED IN as soon as the run exists
 *       ({@link StopOnce}) — a caller gone during {@code createRunForJob} no longer leaves an orphan run
 *       with their keytab or password.</li>
 * </ol>
 * <p>The run infrastructure: {@code graal.connections.test-in-run.infrastructure-id}, otherwise the first
 * TRUSTED Kubernetes infrastructure that the tenant sees (global ones first) and that admits the instance
 * type; none → 501 {@value #NO_INFRASTRUCTURE}.</p>
 */
@Slf4j
@Service
public class ConnectionTestRunManager implements ConnectionTestRunInputPort {

    /** The feature named by the 501 when no infrastructure can carry the test run. */
    static final String NO_INFRASTRUCTURE = "connection-test/infrastructure";

    private final JobRepositoryAdapter jobRepositoryAdapter;
    private final InfrastructureRepositoryAdapter infrastructureRepositoryAdapter;
    private final ObjectProvider<JobManagerInputPort> jobs;
    private final boolean enabled;
    private final Duration timeout;
    private final Duration pollInterval;
    private final String infrastructureId;
    private final String instanceType;
    private final long jobTimeoutSeconds;
    /** The tests in flight on this replica: {@code <tenant>/<lock key>} ({@link ConnectionTestRuns#lockKey}). */
    private final java.util.Set<String> inFlight = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** The {@code Retry-After} delay of the 429 {@code CONNECTION_TEST_IN_PROGRESS}. */
    static final int IN_PROGRESS_RETRY_AFTER_SECONDS = 30;

    /** Bound of the detached stop of the test run. */
    static final Duration STOP_TIMEOUT = Duration.ofSeconds(60);

    /** The clock of the checks; adjustable by tests. */
    java.time.Clock clock = java.time.Clock.systemUTC();

    /** The scheduler, to delete the objects of a finished test run; by setter (tests build by hand). */
    private ObjectProvider<graal.systems.system.adapter.JobSchedulerAdapter> schedulers;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setSchedulers(ObjectProvider<graal.systems.system.adapter.JobSchedulerAdapter> schedulers) {
        this.schedulers = schedulers;
    }

    /**
     * The transaction of the database check and of the run creation (K2/K4 review, minor 1); by setter (tests
     * build by hand, without a database: no transaction, the lock of the mocked repository is authoritative).
     */
    private org.springframework.transaction.ReactiveTransactionManager transactionManager;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setTransactionManager(org.springframework.transaction.ReactiveTransactionManager transactionManager) {
        this.transactionManager = transactionManager;
    }

    /** The Keycloak origin, for the tenant's system identity that stops the run. */
    private String issuers;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setIssuers(@Value("${keycloak.issuers:}") String issuers) {
        this.issuers = issuers;
    }

    public ConnectionTestRunManager(JobRepositoryAdapter jobRepositoryAdapter,
                                    InfrastructureRepositoryAdapter infrastructureRepositoryAdapter,
                                    ObjectProvider<JobManagerInputPort> jobs,
                                    @Value("${graal.connections.test-in-run.enabled:false}") boolean enabled,
                                    @Value("${graal.connections.test-in-run.timeout:PT45S}") Duration timeout,
                                    @Value("${graal.connections.test-in-run.poll-interval:PT1S}") Duration pollInterval,
                                    @Value("${graal.connections.test-in-run.infrastructure-id:}") String infrastructureId,
                                    @Value("${graal.connections.test-in-run.instance-type:Standard_General_G0_v1}") String instanceType,
                                    @Value("${graal.connections.test-in-run.job-timeout-seconds:120}") long jobTimeoutSeconds) {
        this.jobRepositoryAdapter = jobRepositoryAdapter;
        this.infrastructureRepositoryAdapter = infrastructureRepositoryAdapter;
        this.jobs = jobs;
        this.enabled = enabled;
        if (timeout == null || timeout.isNegative() || timeout.isZero()) {
            throw new IllegalStateException("graal.connections.test-in-run.timeout must be a positive duration (GRAAL_CONNECTIONS_TEST_IN_RUN_TIMEOUT)");
        }
        this.timeout = timeout;
        this.pollInterval = pollInterval == null || pollInterval.isNegative() || pollInterval.isZero() ? Duration.ofSeconds(1) : pollInterval;
        this.infrastructureId = StringUtils.trimToEmpty(infrastructureId);
        this.instanceType = instanceType;
        this.jobTimeoutSeconds = Math.max(30, jobTimeoutSeconds);
    }

    /**
     * ADR 0114, lot K4: the wait of a KERBERIZED test ({@code graal.connections.test-in-run.kerberos-timeout},
     * PT55S: under the 60 s of the ingress NGINX controller) — pod, {@code kinit}, then a JVM client.
     */
    private Duration kerberosTimeout = Duration.ofSeconds(55);

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setKerberosTimeout(@Value("${graal.connections.test-in-run.kerberos-timeout:PT55S}") Duration kerberosTimeout) {
        if (kerberosTimeout == null || kerberosTimeout.isNegative() || kerberosTimeout.isZero()) {
            throw new IllegalStateException("graal.connections.test-in-run.kerberos-timeout must be a positive duration "
                    + "(GRAAL_CONNECTIONS_TEST_IN_RUN_KERBEROS_TIMEOUT)");
        }
        this.kerberosTimeout = kerberosTimeout;
    }

    @Override
    public boolean enabled() {
        return this.enabled;
    }

    @Override
    public Mono<ConnectionTestResult> test(Tenant tenant, Project project, DataConnection connection, String secret) {
        return test(tenant, project, connection, secret, null);
    }

    @Override
    public Mono<ConnectionTestResult> test(Tenant tenant, Project project, DataConnection connection, String secret, String infrastructureId) {
        String key = tenant.getId() + "/" + ConnectionTestRuns.lockKey(connection);
        return Mono.defer(() -> {
            if (!this.inFlight.add(key)) {
                return Mono.error(inProgress(connection));
            }
            // The slot is given back BEFORE the caller receives the result (doFinally would run after: a second test
            // launched as soon as the response is received would still hit it).
            return launch(tenant, project, connection, secret, infrastructureId)
                    .doOnSuccess(result -> this.inFlight.remove(key))
                    .doOnError(error -> this.inFlight.remove(key))
                    .doOnCancel(() -> this.inFlight.remove(key));
        });
    }

    private Mono<ConnectionTestResult> launch(Tenant tenant, Project project, DataConnection connection, String secret, String infrastructureId) {
        long start = System.nanoTime();
        JobManagerInputPort jobManager = this.jobs.getObject();
        ConnectionTestRuns.Launch launch = new ConnectionTestRuns.Launch(connection, secret, this.instanceType, this.jobTimeoutSeconds);
        // ADR 0114, K4: a Kerberos run starts a JVM client (hdfs, Spark, Kafka tools) after kinit: its own timeout.
        Duration wait = ConnectionTestRuns.kerberos(connection) ? this.kerberosTimeout : this.timeout;
        Mono<String> where = StringUtils.isNotBlank(infrastructureId) ? Mono.just(infrastructureId.strip()) : infrastructure(tenant);
        return where
                .flatMap(infrastructure -> testJob(tenant, project, jobManager)
                        .flatMap(job -> {
                            String lockKey = ConnectionTestRuns.lockKey(connection);
                            JobRun run = new JobRun();
                            run.setInfrastructureId(infrastructure);
                            run.setName("Connection test " + StringUtils.defaultIfBlank(connection.getName(), connection.getId()));
                            run.setDescription("Test of connection " + connection.getId() + " from graal-run");
                            Metadata metadata = new Metadata();
                            metadata.set(ConnectionTestRuns.RUN_MARKER, connection.getId());
                            metadata.set(ConnectionTestRuns.RUN_LOCK, lockKey);
                            run.setMetadata(metadata);
                            // K2/K4 review, minor 1: (tenant, key) lock, running runs and run write in ONE
                            // transaction — the run is only visible to other replicas at commit, the lock stops them before.
                            Mono<JobRun> create = this.jobRepositoryAdapter.tryLockConnectionTest(tenant, lockKey)
                                    .defaultIfEmpty(false)
                                    .flatMap(locked -> locked
                                            ? refuseIfRunning(tenant, job, connection, lockKey).thenReturn(true)
                                            : Mono.<Boolean>error(inProgress(connection)))
                                    .flatMap(ignored -> jobManager.createRunForJob(tenant, job.getId(), run))
                                    .contextWrite(ctx -> ctx.put(ConnectionTestRuns.Launch.class, launch));
                            if (this.transactionManager != null) {
                                create = org.springframework.transaction.reactive.TransactionalOperator.create(this.transactionManager)
                                        .transactional(create);
                            }
                            Mono<JobRun> creation = create;
                            return Mono.deferContextual(ctx -> {
                                StopOnce stopper = new StopOnce(tenant, job);
                                // Detached from the caller (suppressCancel): once gone, the creation runs to completion, and the created
                                // run is stopped as soon as it exists if the wait is already over (caller gone).
                                java.util.concurrent.CompletableFuture<JobRun> created = creation
                                        .doOnNext(r -> stopper.created(r.getId()))
                                        .contextWrite(ctx)
                                        .toFuture();
                                return Mono.fromFuture(created, true)
                                        .flatMap(started -> await(tenant, job.getId(), started.getId(), start, wait))
                                        // Result, timeout, error or caller gone: the run stops.
                                        .doFinally(stopper::finished);
                            });
                        }));
    }

    /**
     * The stop of a test run, ONCE, when the run exists AND the wait is over — in either order
     * (K2/K4 review, minor 1: the caller can leave during {@code createRunForJob}, before the run exists).
     */
    final class StopOnce {
        private final Tenant tenant;
        private final Job job;
        private final java.util.concurrent.atomic.AtomicReference<String> runId = new java.util.concurrent.atomic.AtomicReference<>();
        private final java.util.concurrent.atomic.AtomicReference<reactor.core.publisher.SignalType> finished = new java.util.concurrent.atomic.AtomicReference<>();
        private final java.util.concurrent.atomic.AtomicBoolean stopped = new java.util.concurrent.atomic.AtomicBoolean();

        StopOnce(Tenant tenant, Job job) {
            this.tenant = tenant;
            this.job = job;
        }

        void created(String id) {
            this.runId.set(id);
            stopIfDue();
        }

        void finished(reactor.core.publisher.SignalType signal) {
            this.finished.set(signal);
            stopIfDue();
        }

        private void stopIfDue() {
            String id = this.runId.get();
            reactor.core.publisher.SignalType signal = this.finished.get();
            if (id != null && signal != null && this.stopped.compareAndSet(false, true)) {
                stopDetached(this.tenant, this.job, id, signal);
            }
        }
    }

    /** Explicit 429: a test of this connection is already in flight. */
    private static graal.systems.core.TooManyRequestsException inProgress(DataConnection connection) {
        return new graal.systems.core.TooManyRequestsException(graal.systems.system.StandardErrorCodes.CONNECTION_TEST_IN_PROGRESS
                .getError(connection.getId(), IN_PROGRESS_RETRY_AFTER_SECONDS), IN_PROGRESS_RETRY_AFTER_SECONDS);
    }

    /**
     * An unfinished test run of the SAME key (Kerberos identity or connection; a run from before the key: the
     * same connection), younger than the job deadline (beyond it, its status is only a leftover): 429, whichever
     * replica launched it. The connections of an identity belong to its project, hence to the same test job.
     */
    private Mono<Void> refuseIfRunning(Tenant tenant, Job job, DataConnection connection, String lockKey) {
        java.time.Instant oldest = this.clock.instant().minusSeconds(this.jobTimeoutSeconds + 60);
        return this.jobRepositoryAdapter.findRunsByJobId(tenant, job)
                .filter(r -> r.getMetadata() != null && r.getMetadata().any().get(ConnectionTestRuns.RUN_MARKER) != null)
                .filter(r -> {
                    Object key = r.getMetadata().any().get(ConnectionTestRuns.RUN_LOCK);
                    return key == null ? connection.getId().equals(r.getMetadata().any().get(ConnectionTestRuns.RUN_MARKER))
                            : lockKey.equals(key);
                })
                .filter(r -> !RunStatuses.isTerminal(r.getStatus()))
                .filter(r -> r.getCreated() == null || r.getCreated().isAfter(oldest))
                .next()
                .flatMap(r -> Mono.<Void>error(inProgress(connection)));
    }

    /** {@link #stop}, detached from the response and bounded; a failure is logged. */
    private void stopDetached(Tenant tenant, Job job, String runId, reactor.core.publisher.SignalType signal) {
        stop(tenant, job, runId)
                .timeout(STOP_TIMEOUT)
                .onErrorResume(e -> {
                    log.warn("Connection test: run {}/{} not stopped ({}) — {}", job.getId(), runId, signal, e.toString());
                    return Mono.empty();
                })
                .subscribe();
    }

    /**
     * Stopping the test run, under the tenant's SYSTEM identity (the {@code system} job is not the caller's):
     * finished, its Kubernetes objects are deleted (the run Secret goes with its Job); still running, it is
     * killed through the path of a PATCH {@code killed} (cleanup, usage, status).
     */
    Mono<Void> stop(Tenant tenant, Job job, String runId) {
        JobManagerInputPort jobManager = this.jobs.getObject();
        graal.systems.system.adapter.JobSchedulerAdapter scheduler = this.schedulers == null ? null : this.schedulers.getIfAvailable();
        Mono<Void> stopping = this.jobRepositoryAdapter.findRunByJobIdAndRunId(tenant, job.getId(), runId)
                .flatMap(old -> {
                    if (RunStatuses.isTerminal(old.getStatus())) {
                        log.info("Connection test: run {}/{} finished ({}), objects deleted", job.getId(), runId, old.getStatus());
                        return scheduler == null ? Mono.<Void>empty() : scheduler.cleanForRun(tenant, job, old);
                    }
                    log.info("Connection test: run {}/{} still {} at the end of the wait, killed", job.getId(), runId, old.getStatus());
                    JobRun next = copy(old);
                    next.setStatus("killed");
                    return jobManager.updateRun(tenant, job, old, next).then();
                });
        return graal.systems.core.SystemAuthentications.runAsSystem(stopping, tenant.getId(), this.issuers);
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

    /** The result stored by {@code EventManager}, or the end without a result; at most {@code timeout}. */
    Mono<ConnectionTestResult> await(Tenant tenant, String jobId, String runId, long start) {
        return await(tenant, jobId, runId, start, this.timeout);
    }

    /** The same, at most {@code wait}. */
    Mono<ConnectionTestResult> await(Tenant tenant, String jobId, String runId, long start, Duration wait) {
        // K4 test bench (2026-11-25): RunEventWatcher emitted `prestop` (terminal status set, no end) THEN
        // `complete`/`failed` (log, artifacts, Kerberos reason); a reading falling between the two returned "ended
        // without a result" (1 time in 3 on the bench), hence a 5 s wait after any terminal status without result.
        // Removed on 2026-11-26: the terminal status is now only written by the end event, in the same update as the
        // result (EventManager#statusOf, RunEventWatcher#STOPPING). A terminal run without a result will not get one
        // anymore.
        return Flux.interval(this.pollInterval, this.pollInterval)
                .concatMap(tick -> this.jobRepositoryAdapter.findRunByJobIdAndRunId(tenant, jobId, runId)
                        .onErrorResume(e -> {
                            log.warn("Connection test: run {} unreadable ({})", runId, e.getClass().getSimpleName());
                            return Mono.empty();
                        }))
                .filter(run -> ConnectionTestRuns.resultOf(run).isPresent() || RunStatuses.isTerminal(run.getStatus()))
                .next()
                .map(run -> ConnectionTestRuns.resultOf(run)
                        .orElseGet(() -> ConnectionTestRuns.endedWithoutResult(run.getStatus(), elapsed(start))))
                .timeout(wait, Mono.fromSupplier(() -> {
                    log.info("Connection test: run {}/{} with no result after {}", jobId, runId, wait);
                    return ConnectionTestRuns.timedOut(wait, elapsed(start));
                }));
    }

    /** The project's test job; created once (two concurrent creations: the oldest is used afterwards). */
    private Mono<Job> testJob(Tenant tenant, Project project, JobManagerInputPort jobManager) {
        return this.jobRepositoryAdapter.findSystemJobsByProjectAndName(tenant, project.getId(), ConnectionTestRuns.JOB_NAME)
                .filter(ConnectionTestRuns::isTestJob)
                .next()
                .switchIfEmpty(Mono.defer(() -> jobManager.createJob(tenant, project,
                        ConnectionTestRuns.newTestJob(this.instanceType, this.jobTimeoutSeconds))));
    }

    /** The infrastructure of the test run (see the class Javadoc). */
    Mono<String> infrastructure(Tenant tenant) {
        if (!this.infrastructureId.isEmpty()) {
            return Mono.just(this.infrastructureId);
        }
        return this.infrastructureRepositoryAdapter.findInfrastructures(tenant)
                .filter(i -> i.isTrusted() && i.getTarget() instanceof KubernetesTarget)
                .filter(i -> i.getAllowedInstanceTypes() == null || i.getAllowedInstanceTypes().isEmpty()
                        || i.getAllowedInstanceTypes().contains(this.instanceType))
                .sort(Comparator.<Infrastructure, Boolean>comparing(i -> "private".equalsIgnoreCase(i.getType()))
                        .thenComparing(Infrastructure::getCreated, Comparator.nullsLast(Comparator.naturalOrder()))
                        .thenComparing(Infrastructure::getId, Comparator.nullsLast(Comparator.naturalOrder())))
                .next()
                .map(Infrastructure::getId)
                .switchIfEmpty(Mono.error(() -> new FeatureDisabledException(NO_INFRASTRUCTURE)));
    }

    private static long elapsed(long start) {
        return (System.nanoTime() - start) / 1_000_000;
    }
}
