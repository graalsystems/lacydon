package graal.systems.system.yarn;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.springframework.r2dbc.core.DatabaseClient;
import reactor.core.publisher.Mono;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;

/**
 * The state of YARN applications in distributed mode ({@code s_system.yarn_application_state}, ADR 0054, phase
 * 2):
 * one row per application, created at submission (tenant, job and run set by graal-api), whose state the bridge
 * rewrites (opaque JSON for graal-api) and re-reads after a restart.
 */
public class YarnApplicationStates {

    /** A row: which run the application belongs to, and the state the bridge wrote there (may be null). */
    public record Row(String applicationId, String tenantId, String jobId, String runId, String state) {
    }

    private final DatabaseClient db;

    public YarnApplicationStates(DatabaseClient db) {
        this.db = db;
    }

    /** At submission: the application's row (idempotent; an ID already taken is not reassigned). */
    public Mono<Void> create(String applicationId, String tenantId, String jobId, String runId) {
        return this.db.sql("""
                        insert into s_system.yarn_application_state (application_id, tenant_id, job_id, run_id, state, updated)
                        values (:a, :t, :j, :r, null, :u) on conflict (application_id) do nothing""")
                .bind("a", applicationId).bind("t", tenantId).bind("j", jobId).bind("r", runId)
                .bind("u", OffsetDateTime.now(ZoneOffset.UTC))
                .fetch().rowsUpdated().then();
    }

    public Mono<Row> find(String applicationId) {
        return this.db.sql("select application_id, tenant_id, job_id, run_id, state from s_system.yarn_application_state "
                        + "where application_id = :a")
                .bind("a", applicationId)
                .map((row, meta) -> new Row(row.get("application_id", String.class), row.get("tenant_id", String.class),
                        row.get("job_id", String.class), row.get("run_id", String.class), row.get("state", String.class)))
                .one();
    }

    /** The state written by the bridge; {@code false} if the application has no row (never submitted by graal-api). */
    public Mono<Boolean> save(String applicationId, String state) {
        return this.db.sql("update s_system.yarn_application_state set state = :s, updated = :u where application_id = :a")
                .bind("s", state).bind("u", OffsetDateTime.now(ZoneOffset.UTC)).bind("a", applicationId)
                .fetch().rowsUpdated().map(n -> n > 0);
    }
}
