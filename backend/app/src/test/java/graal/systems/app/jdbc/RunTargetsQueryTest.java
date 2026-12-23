package graal.systems.app.jdbc;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.app.liquibase.GraalMigrations;
import graal.systems.core.Tenant;
import graal.systems.jdbc.cluster.ReplicaTestDatabase;
import graal.systems.system.Job;
import graal.systems.system.JobRun;
import graal.systems.system.storage.job.jdbc.R2dbcJobRepositoryAdapterImpl;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.DefaultResourceLoader;
import tools.jackson.databind.json.JsonMapper;

import java.sql.Connection;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The cleanup of a deleted job (2026-11-25) no longer reads all its runs: only where they ran, the DISTINCT
 * ({@code infrastructure_id}, {@code device_id}) pairs, bounded to the tenant. Against a real migrated PostgreSQL.
 */
class RunTargetsQueryTest {

    private static ReplicaTestDatabase db;

    @BeforeAll
    static void migrate() throws Exception {
        db = ReplicaTestDatabase.create("run_targets");
        GraalMigrations migrations = new GraalMigrations(db.dataSource(), "graal", Map.of());
        migrations.setResourceLoader(new DefaultResourceLoader());
        migrations.afterPropertiesSet();
    }

    private static String value(String v) {
        return v == null ? "null" : "'" + v + "'";
    }

    private static void run(Statement statement, String tenant, String job, String infrastructure, String device) throws Exception {
        run(statement, tenant, "p", job, infrastructure, device);
    }

    private static void run(Statement statement, String tenant, String project, String job, String infrastructure, String device) throws Exception {
        statement.executeUpdate("insert into s_system.run (id, tenant_id, project_id, job_id, name, status, infrastructure_id, device_id, created, updated) values ('"
                + UUID.randomUUID() + "', '" + tenant + "', '" + project + "', '" + job + "', 'r', 'complete', " + value(infrastructure) + ", " + value(device) + ", now(), now())");
    }

    @Test
    @DisplayName("where the runs of a job have run: distinct pairs, of the tenant only, without reading the runs")
    void distinctTargetsOfTheTenantOnly() throws Exception {
        String job = UUID.randomUUID().toString();
        try (Connection connection = db.connections().open(); Statement statement = connection.createStatement()) {
            // Only the run rows count here: the foreign key to the job is suspended for this session.
            statement.execute("set session_replication_role = replica");
            run(statement, "t-a", job, "infra-1", null);
            run(statement, "t-a", job, "infra-1", null);
            run(statement, "t-a", job, "infra-1", null);
            run(statement, "t-a", job, null, "device-1");
            run(statement, "t-a", job, null, null);
            // Same job identifier in ANOTHER tenant: never returned.
            run(statement, "t-b", job, "infra-of-b", null);
        }
        R2dbcJobRepositoryAdapterImpl jobs = new R2dbcJobRepositoryAdapterImpl(db.newDatabaseClient(), JsonMapper.builder().build());
        Tenant a = new Tenant();
        a.setId("t-a");
        Job j = new Job();
        j.setId(job);

        List<JobRun> targets = jobs.findRunTargetsByJobId(a, j).collectList().block();

        assertThat(targets).extracting(JobRun::getInfrastructureId, JobRun::getDeviceId).containsExactlyInAnyOrder(
                org.assertj.core.groups.Tuple.tuple("infra-1", null),
                org.assertj.core.groups.Tuple.tuple(null, "device-1"),
                org.assertj.core.groups.Tuple.tuple(null, null));
        assertThat(targets).extracting(JobRun::getId).containsOnlyNulls();
    }

    @Test
    @DisplayName("where the runs of a PROJECT have run (cleanup of a deleted project): distinct pairs, of the tenant and the project only")
    void distinctTargetsOfTheProjectOnly() throws Exception {
        String project = UUID.randomUUID().toString();
        try (Connection connection = db.connections().open(); Statement statement = connection.createStatement()) {
            statement.execute("set session_replication_role = replica");
            run(statement, "t-a", project, "job-1", "infra-1", null);
            run(statement, "t-a", project, "job-2", "infra-1", null);
            run(statement, "t-a", project, "job-2", null, "device-1");
            // Another project of the same tenant, and the same project identifier in ANOTHER tenant: never returned.
            run(statement, "t-a", "other-project", "job-3", "infra-other-project", null);
            run(statement, "t-b", project, "job-4", "infra-of-b", null);
        }
        R2dbcJobRepositoryAdapterImpl jobs = new R2dbcJobRepositoryAdapterImpl(db.newDatabaseClient(), JsonMapper.builder().build());
        Tenant a = new Tenant();
        a.setId("t-a");
        graal.systems.system.Project p = new graal.systems.system.Project();
        p.setId(project);

        List<JobRun> targets = jobs.findRunTargetsByProject(a, p).collectList().block();

        assertThat(targets).extracting(JobRun::getInfrastructureId, JobRun::getDeviceId).containsExactlyInAnyOrder(
                org.assertj.core.groups.Tuple.tuple("infra-1", null),
                org.assertj.core.groups.Tuple.tuple(null, "device-1"));
    }
}
