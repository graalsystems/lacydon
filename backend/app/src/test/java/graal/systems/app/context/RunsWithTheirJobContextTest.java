/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */
package graal.systems.app.context;

import graal.systems.core.SystemAuthentications;
import graal.systems.core.Tenant;
import graal.systems.system.InstanceType;
import graal.systems.system.ResourceUsage;
import graal.systems.system.RunFootprint;
import graal.systems.system.RunWithJob;
import graal.systems.system.adapter.JobRepositoryAdapter;
import graal.systems.system.port.InstanceTypeManagerInputPort;
import graal.systems.system.port.JobManagerInputPort;
import graal.systems.system.port.ResourceUsageInputPort;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/** The lists of runs with their job, on the real database, on a tenant that has more runs than one statement may leave waiting. */
class RunsWithTheirJobContextTest extends FullContextTest {

    private static final String TENANT = "rj-tenant";
    private static final int RUNS = 900;
    private static final String SMALL = "Standard_Development_D1_v1";
    private static final String LARGER = "Standard_Development_D2_v1";
    private static final Duration PATIENCE = Duration.ofSeconds(40);

    private final Tenant tenant = new Tenant();

    @BeforeEach
    void seed() {
        this.tenant.setId(TENANT);
        this.tenant.setSku("free");
        clean();
        FullContext.sql(
                "insert into s_system.job(id, identity_id, scope, tenant_id, project_id, created, description, max_retries, metadata, labels, "
                        + "name, notifications, libraries, secrets, options, parameters, schedule, timeout_seconds, updated, owner, is_continuous) "
                        + "select 'rj-job-' || i, null, 'user', '" + TENANT + "', 'rj-project', timestamp '2026-01-01', 'runs with their job', 0, '{}', '{}', "
                        + "'rj-job-' || i, '{}', '[]', '[]', case when i = 3 then '{\"type\":\"of-another-version\"}' "
                        + "else '{\"type\":\"bash\",\"instance_type\":\"" + SMALL + "\"}' end, "
                        + "'[]', null, 0, timestamp '2026-01-01', 'rj-owner', false from generate_series(1, 3) i",
                // A third of the runs belong to each job.
                "insert into s_system.run(id, tenant_id, project_id, job_id, infrastructure_id, device_id, created, description, "
                        + "is_continuous, metadata, name, owner, status, parameters, updated, instance_type) "
                        + "select 'rj-run-' || i, '" + TENANT + "', 'rj-project', 'rj-job-' || (1 + i % 3), 'rj-infrastructure', null, "
                        + "timestamp '2026-01-01' + i * interval '1 second', 'live', false, '{}', 'run ' || i, 'rj-owner', 'running', '[]', "
                        // One run in two asked for a larger instance than its job.
                        + "timestamp '2026-01-01', case when i % 2 = 0 then '" + LARGER + "' end from generate_series(1, " + RUNS + ") i");
    }

    @AfterEach
    void clean() {
        FullContext.sql("delete from s_system.run where tenant_id = '" + TENANT + "'",
                "delete from s_system.job where tenant_id = '" + TENANT + "'");
    }

    @Test
    @Timeout(60)
    @DisplayName("the live runs of a tenant that has 900 come with their job; what a launch counts for its quota")
    void theLiveRunsComeWithTheirJob() {
        List<RunWithJob> live = this.context.getBean(JobRepositoryAdapter.class)
                .findRunsOnInfrastructuresByStatuses(this.tenant, List.of("running")).collectList().block(PATIENCE);

        assertThat(live).hasSize(RUNS).allSatisfy(line -> assertThat(line.getJob().getId()).isEqualTo(line.getRun().getJobId()));
        // A job this version cannot read is counted without its options, and stops nothing.
        assertThat(live).filteredOn(line -> line.getJob().getOptions() == null).hasSize(RUNS / 3)
                .allSatisfy(line -> assertThat(line.getJob().getId()).isEqualTo("rj-job-3"));

        // Each run weighs the size it asked for, or else the size of its job: a run does not lend its size to the others of its job.
        Map<String, InstanceType> types = this.context.getBean(InstanceTypeManagerInputPort.class).findInstanceTypes(this.tenant)
                .collectMap(InstanceType::getId).block(PATIENCE);
        RunFootprint expected = IntStream.rangeClosed(1, RUNS).filter(i -> i % 3 != 2)
                .mapToObj(i -> RunFootprint.ofInstanceType(i % 2 == 0 ? LARGER : SMALL, types)).reduce(RunFootprint.ZERO, RunFootprint::plus);
        assertThat(RunFootprint.ofInstanceType(LARGER, types)).isNotEqualTo(RunFootprint.ofInstanceType(SMALL, types));
        assertThat(this.context.getBean(ResourceUsageInputPort.class).currentUsage(this.tenant).block(PATIENCE))
                .isEqualTo(new ResourceUsage(RUNS, 0, expected.milliCpus(), expected.memoryMb()));
    }

    @Test
    @Timeout(60)
    @DisplayName("the latest runs, asked by the hundred, come in the order of their creation")
    void theLatestRunsAskedByTheHundred() {
        List<RunWithJob> latest = SystemAuthentications.runAsSystem(this.context.getBean(JobManagerInputPort.class)
                .findLatestRuns(this.tenant, 100, Optional.empty(), Optional.empty()).collectList(), TENANT, "").block(PATIENCE);

        assertThat(latest).extracting(line -> line.getRun().getId())
                .containsExactlyElementsOf(IntStream.iterate(RUNS, i -> i > RUNS - 100, i -> i - 1).mapToObj(i -> "rj-run-" + i).toList());
    }

    @Test
    @Timeout(60)
    @DisplayName("the runs of an owner since a date, for the limits of an agent")
    void theRunsOfAnOwner() {
        List<RunWithJob> mine = this.context.getBean(JobRepositoryAdapter.class)
                .findRunsByOwnerSince(this.tenant, "rj-owner", Instant.parse("2025-12-31T00:00:00Z")).collectList().block(PATIENCE);

        assertThat(mine).extracting(line -> line.getRun().getId())
                .containsExactlyElementsOf(IntStream.iterate(RUNS, i -> i > 0, i -> i - 1).mapToObj(i -> "rj-run-" + i).toList());
        assertThat(mine).filteredOn(line -> line.getJob().getOptions() == null).hasSize(RUNS / 3);
    }
}
