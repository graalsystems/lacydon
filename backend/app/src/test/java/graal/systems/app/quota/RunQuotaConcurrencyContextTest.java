package graal.systems.app.quota;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.app.context.FullContext;
import graal.systems.app.context.FullContextTest;
import graal.systems.core.InternalException;
import graal.systems.core.Metadata;
import graal.systems.core.Tenant;
import graal.systems.system.BashOptions;
import graal.systems.system.Job;
import graal.systems.system.JobRun;
import graal.systems.system.Quota;
import graal.systems.system.ResourceUsage;
import graal.systems.system.adapter.JobRepositoryAdapter;
import graal.systems.system.port.QuotaManagerInputPort;
import graal.systems.system.port.ResourceUsageInputPort;
import graal.systems.system.scheduler.k8s.QuotaEnforcerJobEnricher;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.ReactiveTransactionManager;
import org.springframework.transaction.reactive.TransactionalOperator;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * SEC-12 (2026-10-06, {@code fix/quotas-atomiques}): the quota check and the run write are
 * atomic PER TENANT. On a real PostgreSQL and the real beans, {@value #LAUNCHES} simultaneous
 * launches, each in its own transaction like {@code JobManager#createRunForJob}: check
 * ({@link QuotaEnforcerJobEnricher}), run write, then 300 ms before the commit — the place of
 * Kubernetes scheduling. With {@code run.max.parallel} = {@value #LIMIT}, never more than
 * {@value #LIMIT} runs written.
 *
 * <p>The control replays the same thing WITHOUT the lock (usage read directly): all launches
 * count zero run before any commits, and all pass. That is what the lock prevents; if the
 * control stopped exceeding, the first test would prove nothing anymore.</p>
 *
 * <p>Not through HTTP: in the harness, no infrastructure knows how to schedule, the transaction of
 * {@code createRunForJob} ends there in a rollback and leaves no run to count.</p>
 */
class RunQuotaConcurrencyContextTest extends FullContextTest {

    static final String TENANT = "rq-concurrence";
    static final String PROJECT = "rq-concurrence-project";
    static final String INFRA = "rq-concurrence-infra";
    static final int LAUNCHES = 6;
    static final int LIMIT = 2;
    static final Duration SCHEDULING = Duration.ofMillis(300);

    Tenant tenant;
    Job job;

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
        this.tenant = new Tenant();
        this.tenant.setId(TENANT);
        this.tenant.setSku("free");
        String jobId = "rq-job-" + UUID.randomUUID();
        FullContext.sql(
                "insert into s_system.quota(id, tenant_id, key, level, scope, name, description, sku, \"limit\") values "
                        + "('rq-conc-parallel', '" + TENANT + "', 'run.max.parallel', 'job', 'tenant', 'Parallel runs', 'SEC-12', null, " + LIMIT + ")",
                "insert into s_system.job(id, identity_id, scope, tenant_id, project_id, created, description, max_retries, metadata, labels, "
                        + "name, notifications, libraries, secrets, options, parameters, schedule, timeout_seconds, updated, owner, is_continuous) values "
                        + "('" + jobId + "', null, 'user', '" + TENANT + "', '" + PROJECT + "', now(), 'concurrence', 0, '{}', '{}', "
                        + "'" + jobId + "', '{}', '[]', '[]', '{\"type\":\"bash\",\"instance_type\":\"Standard_Development_D1_v1\"}', '[]', null, 0, now(), 'c7-user-a', false)");
        this.job = new Job();
        this.job.setId(jobId);
        this.job.setProjectId(PROJECT);
        BashOptions options = new BashOptions();
        options.setInstanceType("Standard_Development_D1_v1");
        this.job.setOptions(options);
    }

    @AfterEach
    void clean() {
        FullContext.sql(
                "delete from s_system.quota where id like 'rq-conc-%'",
                "delete from s_system.run where tenant_id = '" + TENANT + "'",
                "delete from s_system.job where tenant_id = '" + TENANT + "'");
    }

    @Test
    @DisplayName("6 simultaneous launches, run.max.parallel = 2: exactly 2 runs written, 4 QUOTA_EXCEEDED refusals")
    void parallelLaunchesNeverExceedTheQuota() {
        QuotaEnforcerJobEnricher enricher = this.context.getBean(QuotaEnforcerJobEnricher.class);

        List<String> outcomes = launchAll(run -> enricher.verifyAndPrepareForRun(this.tenant, this.job, run).then());

        assertThat(runs()).as("runs written (outcomes: %s)", outcomes).isEqualTo(String.valueOf(LIMIT));
        assertThat(outcomes).filteredOn("launched"::equals).hasSize(LIMIT);
        assertThat(outcomes).filteredOn("QUOTA_EXCEEDED"::equals).hasSize(LAUNCHES - LIMIT);
    }

    @Test
    @DisplayName("control without a lock: the same launches exceed the quota")
    void withoutTheLockTheQuotaIsExceeded() {
        ResourceUsageInputPort usage = this.context.getBean(ResourceUsageInputPort.class);
        QuotaManagerInputPort quotas = this.context.getBean(QuotaManagerInputPort.class);

        // The same check as the enricher for run.max.parallel, WITHOUT lockRunLaunches.
        List<String> outcomes = launchAll(run -> quotas.findQuotaLimitsForTenantOrSkuOrDefault(this.tenant)
                .filter(q -> "run.max.parallel".equals(q.getKey()))
                .map(Quota::getLimit)
                .single()
                .zipWith(usage.currentUsage(this.tenant).map(ResourceUsage::runs))
                .flatMap(t -> t.getT2() + 1 > t.getT1()
                        ? Mono.<Void>error(new IllegalStateException("QUOTA_EXCEEDED"))
                        : Mono.empty()));

        assertThat(Integer.parseInt(runs())).as("runs written without a lock (outcomes: %s)", outcomes).isGreaterThan(LIMIT);
    }

    @Test
    @DisplayName("the real launch path is transactional: the lock holds there until the run is written")
    void theRealLaunchPathIsTransactional() throws NoSuchMethodException {
        Object jobs = this.context.getBean(graal.systems.system.port.JobManagerInputPort.class);
        assertThat(org.springframework.aop.support.AopUtils.isAopProxy(jobs)).as("JobManager behind a proxy").isTrue();
        java.lang.reflect.Method method = graal.systems.system.domain.JobManager.class
                .getMethod("createRunForJob", Tenant.class, String.class, JobRun.class);
        org.springframework.transaction.interceptor.TransactionAttribute attribute =
                new org.springframework.transaction.annotation.AnnotationTransactionAttributeSource()
                        .getTransactionAttribute(method, graal.systems.system.domain.JobManager.class);
        assertThat(attribute).as("@Transactional sur createRunForJob").isNotNull();
        assertThat(attribute.isReadOnly()).isFalse();
    }

    private List<String> launchAll(java.util.function.Function<JobRun, Mono<Void>> check) {
        TransactionalOperator transaction = TransactionalOperator.create(this.context.getBean(ReactiveTransactionManager.class));
        JobRepositoryAdapter jobs = this.context.getBean(JobRepositoryAdapter.class);
        return Flux.range(0, LAUNCHES)
                .flatMap(i -> {
                    JobRun run = run();
                    Mono<String> launch = check.apply(run)
                            .then(jobs.createRunForJob(this.tenant, this.job, run))
                            .delayElement(SCHEDULING)
                            .thenReturn("launched");
                    return transaction.transactional(launch)
                            .onErrorResume(e -> Mono.just(e instanceof InternalException ie
                                    ? ie.getError().getCode()
                                    : String.valueOf(e.getMessage())));
                }, LAUNCHES)
                .collectList()
                .block(Duration.ofSeconds(30));
    }

    private JobRun run() {
        JobRun run = new JobRun();
        run.setId(UUID.randomUUID().toString());
        run.setJobId(this.job.getId());
        run.setProjectId(PROJECT);
        run.setInfrastructureId(INFRA);
        run.setName("concurrence");
        run.setOwner("c7-user-a");
        run.setStatus("unknown");
        run.setMetadata(new Metadata());
        run.setParameters(List.of());
        run.setCreated(Instant.now());
        run.setUpdated(Instant.now());
        return run;
    }

    private static String runs() {
        return FullContext.queryString("select count(*) from s_system.run where tenant_id = '" + TENANT + "'");
    }
}
