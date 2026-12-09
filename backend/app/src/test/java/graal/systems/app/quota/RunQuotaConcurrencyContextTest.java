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
 * SEC-12 (2026-10-06, {@code fix/quotas-atomiques}) : le contrôle des quotas et l'écriture du run sont
 * atomiques PAR LOCATAIRE. Sur un vrai PostgreSQL et les vrais beans, {@value #LAUNCHES} lancements
 * simultanés, chacun dans sa transaction comme {@code JobManager#createRunForJob} : contrôle
 * ({@link QuotaEnforcerJobEnricher}), écriture du run, puis 300 ms avant le commit — la place de
 * l'ordonnancement Kubernetes. Avec {@code run.max.parallel} = {@value #LIMIT}, jamais plus de
 * {@value #LIMIT} runs écrits.
 *
 * <p>Le témoin rejoue la même chose SANS le verrou (l'usage lu directement) : tous les lancements
 * comptent zéro run avant qu'aucun ne commite, et tous passent. C'est ce que le verrou empêche ; si le
 * témoin cessait de dépasser, le premier test ne prouverait plus rien.</p>
 *
 * <p>Pas par HTTP : dans le harnais, aucune infrastructure ne sait ordonnancer, la transaction de
 * {@code createRunForJob} y finit en rollback et ne laisse aucun run à compter.</p>
 */
class RunQuotaConcurrencyContextTest extends FullContextTest {

    static final String TENANT = "rq-concurrence";
    static final String PROJECT = "rq-concurrence-projet";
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
    @DisplayName("6 lancements simultanés, run.max.parallel = 2 : exactement 2 runs écrits, 4 refus QUOTA_EXCEEDED")
    void parallelLaunchesNeverExceedTheQuota() {
        QuotaEnforcerJobEnricher enricher = this.context.getBean(QuotaEnforcerJobEnricher.class);

        List<String> outcomes = launchAll(run -> enricher.verifyAndPrepareForRun(this.tenant, this.job, run).then());

        assertThat(runs()).as("runs écrits (issues : %s)", outcomes).isEqualTo(String.valueOf(LIMIT));
        assertThat(outcomes).filteredOn("lancé"::equals).hasSize(LIMIT);
        assertThat(outcomes).filteredOn("QUOTA_EXCEEDED"::equals).hasSize(LAUNCHES - LIMIT);
    }

    @Test
    @DisplayName("témoin sans verrou : les mêmes lancements dépassent le quota")
    void withoutTheLockTheQuotaIsExceeded() {
        ResourceUsageInputPort usage = this.context.getBean(ResourceUsageInputPort.class);
        QuotaManagerInputPort quotas = this.context.getBean(QuotaManagerInputPort.class);

        // Le même contrôle que l'enrichisseur pour run.max.parallel, SANS lockRunLaunches.
        List<String> outcomes = launchAll(run -> quotas.findQuotaLimitsForTenantOrSkuOrDefault(this.tenant)
                .filter(q -> "run.max.parallel".equals(q.getKey()))
                .map(Quota::getLimit)
                .single()
                .zipWith(usage.currentUsage(this.tenant).map(ResourceUsage::runs))
                .flatMap(t -> t.getT2() + 1 > t.getT1()
                        ? Mono.<Void>error(new IllegalStateException("QUOTA_EXCEEDED"))
                        : Mono.empty()));

        assertThat(Integer.parseInt(runs())).as("runs écrits sans verrou (issues : %s)", outcomes).isGreaterThan(LIMIT);
    }

    @Test
    @DisplayName("le vrai chemin de lancement est transactionnel : le verrou y tient jusqu'à l'écriture du run")
    void theRealLaunchPathIsTransactional() throws NoSuchMethodException {
        Object jobs = this.context.getBean(graal.systems.system.port.JobManagerInputPort.class);
        assertThat(org.springframework.aop.support.AopUtils.isAopProxy(jobs)).as("JobManager derrière un proxy").isTrue();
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
                            .thenReturn("lancé");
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
