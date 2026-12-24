package graal.systems.system.storage.job.jdbc;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.jdbc.cluster.ReplicaTestDatabase;
import graal.systems.system.Job;
import graal.systems.system.JobRun;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Usage-based billing on a REAL PostgreSQL ({@code s_system} changelog run as in production):
 * the actual start of a run ({@code run.started_at}, 2026-10-26). PostgreSQL: Testcontainers on the
 * workstation, the CI sidecar ({@code GRAAL_TEST_POSTGRES_URL}).
 */
class RunBillingOnPostgresTest {

    static final String TENANT = "billing-t";
    static final Instant T0 = Instant.parse("2026-10-26T10:00:00Z");
    static final String STARTED_AT_CHANGESET = "2026-10-26-run-started-at-1-column";

    static ReplicaTestDatabase db;
    static R2dbcJobRepositoryAdapterImpl jobs;

    @BeforeAll
    static void base() throws Exception {
        db = ReplicaTestDatabase.create("run_billing");
        db.migrate("s_system", "classpath:/db/changelog/db.changelog-job-master.xml");
        jobs = new R2dbcJobRepositoryAdapterImpl(db.newDatabaseClient(), tools.jackson.databind.json.JsonMapper.builder().build());
    }

    static String job() throws Exception {
        String job = "job-" + UUID.randomUUID();
        db.execute("insert into s_system.job(id, identity_id, scope, tenant_id, project_id, created, description, max_retries, metadata, labels, "
                + "name, notifications, libraries, secrets, options, parameters, schedule, timeout_seconds, updated, owner, is_continuous) values "
                + "('" + job + "', null, 'user', '" + TENANT + "', 'project', now(), 'j', 0, '{}', '{}', "
                + "'" + job + "', '{}', '[]', '[]', '{\"type\":\"bash\"}', '[]', null, 0, now(), 'u', false)");
        return job;
    }

    static String run(String job, String status, String finishedAt) throws Exception {
        String run = "run-" + UUID.randomUUID();
        db.execute("insert into s_system.run(id, tenant_id, project_id, job_id, infrastructure_id, device_id, created, description, "
                + "is_continuous, metadata, name, owner, status, parameters, updated" + (finishedAt == null ? "" : ", finished_at") + ") values "
                + "('" + run + "', '" + TENANT + "', 'project', '" + job + "', 'infra', null, timestamp '2026-10-26 09:00:00', 'r', false, '{}', 'r', 'u', '"
                + status + "', '[]', now()" + (finishedAt == null ? "" : ", timestamptz '" + finishedAt + "'") + ")");
        return run;
    }

    static void event(String run, String type, String at) throws Exception {
        db.execute("insert into s_system.event(id, tenant_id, type, object_id, object_type, message, at, metadata) values ('"
                + UUID.randomUUID() + "', '" + TENANT + "', '" + type + "', '" + run + "', 'run', 'm', timestamp '" + at + "', '{}')");
    }

    static String query(String sql) {
        return db.newDatabaseClient().sql(sql).map((row, meta) -> String.valueOf(row.get(0))).one().block();
    }

    static JobRun transition(String runId, String status, Instant startedAt) {
        JobRun run = new JobRun();
        run.setId(runId);
        run.setStatus(status);
        run.setUpdated(T0);
        run.setStartedAt(startedAt);
        run.setMetadata(new graal.systems.core.Metadata());
        return run;
    }

    @Test
    @DisplayName("migration: a RUNNING run takes its start from the `started` event already written; without `started`, or finished, it stays null")
    void theMigrationTakesTheStartOfRunsInFlightFromTheirStartedEvent() throws Exception {
        // The database as before the changeset: column absent, changeset not run.
        db.execute("alter table s_system.run drop column if exists started_at");
        db.execute("delete from s_system.databasechangelog where id = '" + STARTED_AT_CHANGESET + "'");
        String job = job();
        String started = run(job, "running", null);
        event(started, "prestart", "2026-10-26 09:00:05");
        event(started, "started", "2026-10-26 09:04:00");
        String pending = run(job, "running", null);
        event(pending, "prestart", "2026-10-26 09:00:05");
        String done = run(job, "complete", "2026-10-26 09:30:00");
        event(done, "started", "2026-10-26 09:02:00");

        db.migrate("s_system", "classpath:/db/changelog/db.changelog-job-master.xml");

        assertThat(query("select started_at = timestamptz '2026-10-26 09:04:00+00' from s_system.run where id = '" + started + "'"))
                .as("started: the instant of its started event").isEqualTo("true");
        assertThat(query("select started_at is null from s_system.run where id = '" + pending + "'"))
                .as("prestart only (Job created, pod pending): not started, nothing invented").isEqualTo("true");
        assertThat(query("select started_at is null from s_system.run where id = '" + done + "'"))
                .as("finished: its usage has already been written, we do not touch it").isEqualTo("true");
    }

    @Test
    @DisplayName("transitionRun sets the start ONCE: a second started (restarted pod) does not move it; read back by the repository")
    void transitionRunKeepsTheFirstStart() throws Exception {
        Tenant tenant = new Tenant();
        tenant.setId(TENANT);
        Job job = new Job();
        job.setId(job());
        String runId = run(job.getId(), "running", null);
        Instant first = T0.minusSeconds(600);

        assertThat(jobs.transitionRun(tenant, job, transition(runId, "running", null), false).block()).isTrue();
        assertThat(jobs.findRunByJobIdAndRunId(tenant, job.getId(), runId).block().getStartedAt()).as("prestart: nothing").isNull();
        assertThat(jobs.transitionRun(tenant, job, transition(runId, "running", first), false).block()).isTrue();
        assertThat(jobs.transitionRun(tenant, job, transition(runId, "running", first.plusSeconds(300)), false).block()).isTrue();
        assertThat(jobs.transitionRun(tenant, job, transition(runId, "complete", null), true).block()).isTrue();

        JobRun stored = jobs.findRunByJobIdAndRunId(tenant, job.getId(), runId).block();
        assertThat(stored.getStartedAt()).isEqualTo(first);
        assertThat(stored.getStatus()).isEqualTo("complete");
    }
}
