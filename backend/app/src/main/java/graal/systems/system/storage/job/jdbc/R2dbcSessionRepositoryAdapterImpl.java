package graal.systems.system.storage.job.jdbc;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.NothingWrittenException;
import graal.systems.core.Tenant;
import graal.systems.system.Session;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.adapter.SessionRepositoryAdapter;
import io.r2dbc.spi.Row;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.r2dbc.core.Parameter;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;

/** {@code s_system.session} (ADR 0042 §5, changelog {@code job-updates-1.14-sessions}) ; dates en {@code timestamptz} (ADR 0031). */
@Service
public class R2dbcSessionRepositoryAdapterImpl implements SessionRepositoryAdapter {

    private final DatabaseClient databaseClient;

    @Autowired
    public R2dbcSessionRepositoryAdapterImpl(DatabaseClient databaseClient) {
        this.databaseClient = databaseClient;
    }

    private static Session map(Row row) {
        Session session = new Session();
        session.setId(row.get("id", String.class));
        session.setTenantId(row.get("tenant_id", String.class));
        session.setWorkspaceId(row.get("workspace_id", String.class));
        session.setProjectId(row.get("project_id", String.class));
        session.setName(row.get("name", String.class));
        session.setKernel(row.get("kernel", String.class));
        session.setOwner(row.get("owner", String.class));
        OffsetDateTime created = row.get("created", OffsetDateTime.class);
        OffsetDateTime used = row.get("last_time_used", OffsetDateTime.class);
        session.setCreated(created == null ? null : created.toInstant());
        session.setLastTimeUsed(used == null ? null : used.toInstant());
        return session;
    }

    @Override
    public Mono<Session> createSession(Tenant tenant, Session session) {
        return this.databaseClient.sql("""
                        insert into s_system.session (id, tenant_id, workspace_id, project_id, name, kernel, owner, created, last_time_used)
                        values (:id, :tenant_id, :workspace_id, :project_id, :name, :kernel, :owner, :created, :last_time_used)
                        """)
                .bind("id", session.getId())
                .bind("tenant_id", tenant.getId())
                .bind("workspace_id", session.getWorkspaceId())
                .bind("project_id", Parameter.fromOrEmpty(session.getProjectId(), String.class))
                .bind("name", session.getName())
                .bind("kernel", session.getKernel())
                .bind("owner", Parameter.fromOrEmpty(session.getOwner(), String.class))
                .bind("created", OffsetDateTime.ofInstant(session.getCreated(), ZoneOffset.UTC))
                .bind("last_time_used", OffsetDateTime.ofInstant(session.getLastTimeUsed(), ZoneOffset.UTC))
                .then()
                .thenReturn(session);
    }

    @Override
    public Flux<Session> findSessions(Tenant tenant) {
        return this.databaseClient.sql("select * from s_system.session where tenant_id = :tenant_id order by created desc")
                .bind("tenant_id", tenant.getId())
                .map((row, meta) -> map(row))
                .all();
    }

    @Override
    public Mono<Session> findSessionById(Tenant tenant, String id) {
        return this.databaseClient.sql("select * from s_system.session where tenant_id = :tenant_id and id = :id")
                .bind("tenant_id", tenant.getId())
                .bind("id", id)
                .map((row, meta) -> map(row))
                .one();
    }

    @Override
    public Mono<Void> touchSession(Tenant tenant, String id, Instant when) {
        return this.databaseClient.sql("""
                        update s_system.session set last_time_used = greatest(last_time_used, :when)
                        where tenant_id = :tenant_id and id = :id
                        """)
                .bind("when", OffsetDateTime.ofInstant(when, ZoneOffset.UTC))
                .bind("tenant_id", tenant.getId())
                .bind("id", id)
                .then();
    }

    @Override
    public Mono<Void> deleteSession(Tenant tenant, String id) {
        return this.databaseClient.sql("delete from s_system.session where tenant_id = :tenant_id and id = :id")
                .bind("tenant_id", tenant.getId())
                .bind("id", id)
                .fetch().rowsUpdated()
                .flatMap(NothingWrittenException.atLeastOne(() -> StandardErrorCodes.SESSION_NOT_FOUND.getError(id)));
    }
}
