package graal.systems.iam.jdbc;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.iam.AuditAction;
import graal.systems.iam.AuditActionCursor;
import graal.systems.iam.AuditActionQuery;
import graal.systems.iam.AuditActionRecord;
import graal.systems.iam.adapter.AuditActionRepositoryAdapter;
import io.r2dbc.spi.Row;
import io.r2dbc.spi.RowMetadata;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;

import static org.springframework.r2dbc.core.Parameter.fromOrEmpty;

/**
 * {@code s_iam.audit_action}: insert and read, nothing else (the table refuses UPDATE, DELETE
 * and TRUNCATE by trigger, changelog {@code iam-updates-0.8}).
 */
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class R2DbcAuditActionRepositoryAdapterImpl implements AuditActionRepositoryAdapter {

    static final BiFunction<Row, RowMetadata, AuditAction> MAPPER = (row, meta) -> AuditAction.builder()
            .id(row.get("id", String.class))
            .tenantId(row.get("tenant_id", String.class))
            .created(row.get("created", Instant.class))
            .principalType(row.get("principal_type", String.class))
            .principalId(row.get("principal_id", String.class))
            .principalName(row.get("principal_name", String.class))
            .azp(row.get("azp", String.class))
            .projectId(row.get("project_id", String.class))
            .resourceType(row.get("resource_type", String.class))
            .resourceId(row.get("resource_id", String.class))
            .action(row.get("action", String.class))
            .operationId(row.get("operation_id", String.class))
            .method(row.get("method", String.class))
            .path(row.get("path", String.class))
            .result(row.get("result", String.class))
            .httpStatus(row.get("http_status", Integer.class))
            .requestId(row.get("request_id", String.class))
            .ip(row.get("ip", String.class))
            // Rows from before iam-updates-1.6 (audit-acteur): actor and nature deduced (the table is not rewritten).
            .actor(firstNonNull(row.get("actor", String.class), AuditAction.actorOf(row.get("principal_type", String.class))))
            .kind(firstNonNull(row.get("kind", String.class), AuditAction.kindOf(row.get("method", String.class))))
            .externalRef(meta.contains("external_ref") ? row.get("external_ref", String.class) : null)
            .build();

    private static String firstNonNull(String value, String fallback) {
        return value != null ? value : fallback;
    }

    private final DatabaseClient databaseClient;

    @Override
    public Mono<Void> insert(AuditAction action) {
        return this.databaseClient
                .sql("""
                        insert into s_iam.audit_action(
                            id, tenant_id, created, principal_type, principal_id, principal_name, azp,
                            project_id, resource_type, resource_id, action, operation_id, method, path,
                            result, http_status, request_id, ip, actor, kind, external_ref
                        ) values (
                            :id, :tenant_id, :created, :principal_type, :principal_id, :principal_name, :azp,
                            :project_id, :resource_type, :resource_id, :action, :operation_id, :method, :path,
                            :result, :http_status, :request_id, :ip, :actor, :kind, :external_ref
                        )
                        """)
                .bind("id", action.id())
                .bind("tenant_id", action.tenantId())
                .bind("created", action.created())
                .bind("principal_type", action.principalType())
                .bind("principal_id", fromOrEmpty(action.principalId(), String.class))
                .bind("principal_name", fromOrEmpty(action.principalName(), String.class))
                .bind("azp", fromOrEmpty(action.azp(), String.class))
                .bind("project_id", fromOrEmpty(action.projectId(), String.class))
                .bind("resource_type", fromOrEmpty(action.resourceType(), String.class))
                .bind("resource_id", fromOrEmpty(action.resourceId(), String.class))
                .bind("action", action.action())
                .bind("operation_id", fromOrEmpty(action.operationId(), String.class))
                .bind("method", action.method())
                .bind("path", action.path())
                .bind("result", action.result())
                .bind("http_status", fromOrEmpty(action.httpStatus(), Integer.class))
                .bind("request_id", fromOrEmpty(action.requestId(), String.class))
                .bind("ip", fromOrEmpty(action.ip(), String.class))
                .bind("actor", fromOrEmpty(action.actor() != null ? action.actor() : AuditAction.actorOf(action.principalType()), String.class))
                .bind("kind", fromOrEmpty(action.kind() != null ? action.kind() : AuditAction.kindOf(action.method()), String.class))
                .bind("external_ref", fromOrEmpty(action.externalRef(), String.class))
                .then();
    }

    @Override
    public Flux<AuditActionRecord> find(String tenantId, AuditActionQuery query, int limit) {
        // created_position: the column as the database writes it, for the cursor (see AuditActionCursor).
        StringBuilder sql = new StringBuilder("select *, to_char(created, 'YYYY-MM-DD\"T\"HH24:MI:SS.US') as created_position"
                + " from s_iam.audit_action where tenant_id = :tenant_id");
        Map<String, Object> binds = new LinkedHashMap<>();
        binds.put("tenant_id", tenantId);
        List<String> clauses = new ArrayList<>();
        if (query.from() != null) {
            clauses.add("created >= cast(:from as timestamp)");
            binds.put("from", utc(query.from()));
        }
        if (query.to() != null) {
            clauses.add("created < cast(:to as timestamp)");
            binds.put("to", utc(query.to()));
        }
        filter(clauses, binds, "principal_type", query.principalType());
        filter(clauses, binds, "principal_id", query.principalId());
        filter(clauses, binds, "project_id", query.projectId());
        filter(clauses, binds, "action", query.action());
        filter(clauses, binds, "result", query.result());
        filter(clauses, binds, "external_ref", query.externalRef());
        if (query.actor() != null) {
            // The rows from before the column: their actor is deduced from the principal type.
            clauses.add("coalesce(actor, case principal_type when 'USER' then 'HUMAN' when 'DEVICE' then 'DEVICE' else 'AGENT' end) = :actor");
            binds.put("actor", query.actor());
        }
        if (query.kind() != null) {
            clauses.add("coalesce(kind, case when method in ('GET', 'HEAD') then 'READ' else 'WRITE' end) = :kind");
            binds.put("kind", query.kind());
        }
        if (query.after() != null) {
            // Strictly AFTER the last row of the previous page, in reading order.
            clauses.add("(created < cast(:after_created as timestamp)"
                    + " or (created = cast(:after_created as timestamp) and id < :after_id))");
            binds.put("after_created", query.after().created());
            binds.put("after_id", query.after().id());
        }
        for (String clause : clauses) {
            sql.append(" and ").append(clause);
        }
        sql.append(" order by created desc, id desc limit :limit");
        binds.put("limit", limit);

        DatabaseClient.GenericExecuteSpec spec = this.databaseClient.sql(sql.toString());
        for (Map.Entry<String, Object> bind : binds.entrySet()) {
            spec = spec.bind(bind.getKey(), bind.getValue());
        }
        return spec.map((row, meta) -> new AuditActionRecord(MAPPER.apply(row, meta),
                new AuditActionCursor(row.get("created_position", String.class), row.get("id", String.class)))).all();
    }

    /**
     * An instant as a UTC {@code timestamp} written as text: the columns are in UTC without time zone, and
     * binding an {@code Instant} would go through the codec, which does not read back in the same time zone.
     */
    private static String utc(Instant instant) {
        return java.time.LocalDateTime.ofInstant(instant, java.time.ZoneOffset.UTC).toString();
    }

    private static void filter(List<String> clauses, Map<String, Object> binds, String column, String value) {
        if (value != null && !value.isBlank()) {
            clauses.add(column + " = :" + column);
            binds.put(column, value);
        }
    }
}
