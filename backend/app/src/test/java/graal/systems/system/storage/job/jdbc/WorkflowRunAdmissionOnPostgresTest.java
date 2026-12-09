// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.storage.job.jdbc;

import graal.systems.app.liquibase.GraalMigrations;
import graal.systems.core.Tenant;
import graal.systems.jdbc.cluster.ReplicaTestDatabase;
import graal.systems.jdbc.r2dbc.CancelSafeR2dbcTransactionManager;
import graal.systems.system.Project;
import graal.systems.system.Workflow;
import graal.systems.system.WorkflowRun;
import graal.systems.system.adapter.WorkflowRepositoryAdapter;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.transaction.reactive.TransactionalOperator;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Lot L2, {@code max_active_runs} sur un VRAI PostgreSQL : N transactions concurrentes (chacune sur sa connexion du
 * pool) font « verrou d'admission, compte, insertion » comme {@code WorkflowManager}. Au plus {@code max} insèrent ;
 * sans le verrou ({@code pg_advisory_xact_lock}), elles lisent toutes le même compte. Nécessite Docker
 * (Testcontainers) ou {@code GRAAL_TEST_POSTGRES_URL} ; N'A PAS ENCORE TOURNÉ (Docker indisponible le 2026-10-21).
 */
class WorkflowRunAdmissionOnPostgresTest {

    private static ReplicaTestDatabase db;

    @BeforeAll
    static void migrate() throws Exception {
        db = ReplicaTestDatabase.create("workflow_admission");
        GraalMigrations migrations = new GraalMigrations(db.dataSource(), "graal", Map.of());
        migrations.setResourceLoader(new DefaultResourceLoader());
        migrations.afterPropertiesSet();
    }

    private static WorkflowRun run(String workflowId) {
        WorkflowRun run = new WorkflowRun();
        run.setId(UUID.randomUUID().toString());
        run.setOwner("owner-1");
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        run.setCreated(now);
        run.setUpdated(now);
        run.setWorkflowId(workflowId);
        run.setProjectId("default");
        run.setInfrastructureId("infrastructure1");
        run.setName("Test");
        run.setStatus("running");
        return run;
    }

    private long admitted(boolean withLock) {
        var connectionFactory = db.newConnectionFactory();
        var client = org.springframework.r2dbc.core.DatabaseClient.create(connectionFactory);
        WorkflowRepositoryAdapter adapter = new R2dbcWorkflowRepositoryAdapterImpl(client, JsonMapper.builder().build());
        TransactionalOperator tx = TransactionalOperator.create(new CancelSafeR2dbcTransactionManager(connectionFactory));
        Tenant tenant = new Tenant();
        tenant.setId("t-admission");
        Project project = new Project();
        project.setId("default");
        Workflow workflow = new Workflow();
        workflow.setId(UUID.randomUUID().toString());
        workflow.setOwner("owner-1");
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        workflow.setCreated(now);
        workflow.setUpdated(now);
        workflow.setProjectId("default");
        workflow.setIdentityId("identity-id1");
        workflow.setName("Test");
        workflow.setMaxActiveRuns(3);
        adapter.createWorkflow(tenant, project, workflow).block(Duration.ofSeconds(30));
        int max = 3;
        List<Boolean> results = Flux.range(0, 16)
                .flatMap(i -> {
                    Mono<Boolean> attempt = (withLock ? adapter.lockRunAdmission(tenant, workflow.getId()) : Mono.<Void>empty())
                            .then(Mono.defer(() -> adapter.countActiveRuns(tenant, workflow.getId())))
                            .flatMap(active -> active >= max
                                    ? Mono.just(false)
                                    : adapter.createRunForWorkflow(tenant, workflow, run(workflow.getId())).thenReturn(true));
                    return tx.transactional(attempt);
                }, 16)
                .collectList().block(Duration.ofSeconds(60));
        assertThat(results).hasSize(16);
        long inserted = adapter.countActiveRuns(tenant, workflow.getId()).block(Duration.ofSeconds(30));
        assertThat(inserted).isEqualTo(results.stream().filter(Boolean::booleanValue).count());
        return inserted;
    }

    @Test
    @DisplayName("16 transactions concurrentes, max_active_runs = 3 : exactement 3 runs insérés, les 13 autres refusées")
    void auPlusMaxRunsActifs() {
        assertThat(admitted(true)).isEqualTo(3);
    }
}
