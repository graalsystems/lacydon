package graal.systems.ai.jdbc;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.ai.AgentApproval;
import graal.systems.ai.AgentEvent;
import graal.systems.ai.AgentPolicy;
import graal.systems.ai.AiException;
import graal.systems.ai.adapter.AgentRepositoryAdapter;
import io.r2dbc.spi.Row;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;

import static graal.systems.ai.jdbc.R2dbcLlmRepositoryAdapterImpl.instant;
import static graal.systems.ai.jdbc.R2dbcLlmRepositoryAdapterImpl.utc;
import static org.springframework.r2dbc.core.Parameter.fromOrEmpty;

/**
 * Le stockage de la gouvernance des agents ({@code db.changelog-ai-updates-0.2-agents.xml}). Les
 * transitions d'une validation sont conditionnelles ({@code where status = :from}) : deux décisions
 * concurrentes, ou deux rejeux, n'en font passer qu'une.
 */
@Service
public class R2dbcAgentRepositoryAdapterImpl implements AgentRepositoryAdapter {

    private static final TypeReference<List<String>> STRINGS = new TypeReference<>() {
    };

    private final DatabaseClient db;
    private final JsonMapper json;

    public R2dbcAgentRepositoryAdapterImpl(DatabaseClient db, JsonMapper json) {
        this.db = db;
        this.json = json;
    }

    private String write(Object value) {
        return value == null ? null : this.json.writeValueAsString(value);
    }

    private List<String> strings(Row row, String column) {
        String text = row.get(column, String.class);
        return text == null || text.isBlank() ? null : this.json.readValue(text, STRINGS);
    }

    // --- politiques ------------------------------------------------------------------------------

    private AgentPolicy policy(Row row) {
        String hours = row.get("active_hours", String.class);
        String limits = row.get("compute_limits", String.class);
        return new AgentPolicy(row.get("id", String.class), row.get("tenant_id", String.class), row.get("principal_id", String.class),
                row.get("name", String.class), row.get("description", String.class), strings(row, "allowed_operations"),
                strings(row, "allowed_projects"), row.get("max_requests_per_hour", Integer.class),
                hours == null || hours.isBlank() ? null : this.json.readValue(hours, AgentPolicy.ActiveHours.class),
                strings(row, "approval_operations"), instant(row, "revoked"), row.get("revoked_by", String.class),
                row.get("revoked_reason", String.class), row.get("created_by", String.class), instant(row, "created"), instant(row, "updated"),
                limits == null || limits.isBlank() ? null : this.json.readValue(limits, graal.systems.ai.ComputeLimits.class));
    }

    @Override
    public Flux<AgentPolicy> findPolicies(String tenantId) {
        return this.db.sql("select * from s_ai.agent_policy where tenant_id = :tenant_id order by name").bind("tenant_id", tenantId)
                .map((row, meta) -> policy(row)).all();
    }

    @Override
    public Mono<AgentPolicy> findPolicy(String tenantId, String id) {
        return this.db.sql("select * from s_ai.agent_policy where tenant_id = :tenant_id and id = :id")
                .bind("tenant_id", tenantId).bind("id", id).map((row, meta) -> policy(row)).one();
    }

    @Override
    public Mono<AgentPolicy> findPolicyByPrincipal(String tenantId, String principalId) {
        return this.db.sql("select * from s_ai.agent_policy where tenant_id = :tenant_id and principal_id = :principal_id")
                .bind("tenant_id", tenantId).bind("principal_id", principalId).map((row, meta) -> policy(row)).one();
    }

    private DatabaseClient.GenericExecuteSpec bindPolicy(DatabaseClient.GenericExecuteSpec spec, AgentPolicy p) {
        return spec.bind("id", p.id()).bind("tenant_id", p.tenantId()).bind("principal_id", p.principalId()).bind("name", p.name())
                .bind("description", fromOrEmpty(p.description(), String.class))
                .bind("allowed_operations", fromOrEmpty(write(p.allowedOperations()), String.class))
                .bind("allowed_projects", fromOrEmpty(write(p.allowedProjects()), String.class))
                .bind("max_requests_per_hour", fromOrEmpty(p.maxRequestsPerHour(), Integer.class))
                .bind("active_hours", fromOrEmpty(write(p.activeHours()), String.class))
                .bind("approval_operations", fromOrEmpty(write(p.approvalOperations()), String.class))
                .bind("compute_limits", fromOrEmpty(write(p.computeLimits()), String.class))
                .bind("revoked", fromOrEmpty(utc(p.revoked()), OffsetDateTime.class))
                .bind("revoked_by", fromOrEmpty(p.revokedBy(), String.class))
                .bind("revoked_reason", fromOrEmpty(p.revokedReason(), String.class))
                .bind("updated", utc(p.updated()));
    }

    @Override
    public Mono<AgentPolicy> createPolicy(AgentPolicy p) {
        DatabaseClient.GenericExecuteSpec spec = this.db.sql("""
                insert into s_ai.agent_policy(id, tenant_id, principal_id, name, description, allowed_operations, allowed_projects,
                    max_requests_per_hour, active_hours, approval_operations, compute_limits, revoked, revoked_by, revoked_reason, created_by, created, updated)
                values (:id, :tenant_id, :principal_id, :name, :description, :allowed_operations, :allowed_projects,
                    :max_requests_per_hour, :active_hours, :approval_operations, :compute_limits, :revoked, :revoked_by, :revoked_reason, :created_by, :created, :updated)""");
        return bindPolicy(spec, p).bind("created_by", fromOrEmpty(p.createdBy(), String.class)).bind("created", utc(p.created()))
                .fetch().rowsUpdated().thenReturn(p)
                .onErrorResume(DataIntegrityViolationException.class,
                        e -> Mono.error(AiException.conflict("ALREADY_EXISTS", "This agent already has a policy")));
    }

    @Override
    public Mono<AgentPolicy> updatePolicy(AgentPolicy p) {
        DatabaseClient.GenericExecuteSpec spec = this.db.sql("""
                update s_ai.agent_policy set principal_id = :principal_id, name = :name, description = :description,
                    allowed_operations = :allowed_operations, allowed_projects = :allowed_projects, max_requests_per_hour = :max_requests_per_hour,
                    active_hours = :active_hours, approval_operations = :approval_operations, compute_limits = :compute_limits, revoked = :revoked, revoked_by = :revoked_by,
                    revoked_reason = :revoked_reason, updated = :updated
                where tenant_id = :tenant_id and id = :id""");
        return bindPolicy(spec, p).fetch().rowsUpdated()
                .flatMap(n -> n == 0 ? Mono.<AgentPolicy>error(AiException.notFound("AGENT_POLICY_NOT_FOUND", "Policy " + p.id() + " does not exist"))
                        : Mono.just(p))
                .onErrorResume(DataIntegrityViolationException.class,
                        e -> Mono.error(AiException.conflict("ALREADY_EXISTS", "This agent already has a policy")));
    }

    @Override
    public Mono<Boolean> deletePolicy(String tenantId, String id) {
        return this.db.sql("delete from s_ai.agent_policy where tenant_id = :tenant_id and id = :id")
                .bind("tenant_id", tenantId).bind("id", id).fetch().rowsUpdated().map(n -> n > 0);
    }

    // --- validations -----------------------------------------------------------------------------

    private static AgentApproval approval(Row row) {
        return new AgentApproval(row.get("id", String.class), row.get("tenant_id", String.class), row.get("principal_id", String.class),
                row.get("policy_id", String.class), row.get("operation_id", String.class), row.get("method", String.class),
                row.get("path", String.class), row.get("query", String.class), row.get("body_sealed", String.class),
                row.get("fingerprint", String.class), row.get("content_type", String.class), row.get("project_id", String.class),
                row.get("status", String.class), instant(row, "requested"), instant(row, "expires"), row.get("decided_by", String.class),
                instant(row, "decided_at"), row.get("comment", String.class), instant(row, "consumed_at"),
                row.get("outcome_status", Integer.class), row.get("summary", String.class));
    }

    @Override
    public Mono<AgentApproval> createApproval(AgentApproval a) {
        return this.db.sql("""
                        insert into s_ai.agent_approval(id, tenant_id, principal_id, policy_id, operation_id, method, path, query, body_sealed,
                            fingerprint, content_type, project_id, status, requested, expires, summary)
                        values (:id, :tenant_id, :principal_id, :policy_id, :operation_id, :method, :path, :query, :body_sealed,
                            :fingerprint, :content_type, :project_id, :status, :requested, :expires, :summary)""")
                .bind("id", a.id()).bind("tenant_id", a.tenantId()).bind("principal_id", a.principalId())
                .bind("policy_id", fromOrEmpty(a.policyId(), String.class)).bind("operation_id", fromOrEmpty(a.operationId(), String.class))
                .bind("method", a.method()).bind("path", a.path()).bind("query", fromOrEmpty(a.query(), String.class))
                .bind("body_sealed", fromOrEmpty(a.bodySealed(), String.class)).bind("fingerprint", a.fingerprint())
                .bind("content_type", fromOrEmpty(a.contentType(), String.class)).bind("project_id", fromOrEmpty(a.projectId(), String.class))
                .bind("status", a.status()).bind("requested", utc(a.requested())).bind("expires", utc(a.expires()))
                .bind("summary", fromOrEmpty(a.summary(), String.class))
                .fetch().rowsUpdated().thenReturn(a);
    }

    @Override
    public Mono<AgentApproval> findApproval(String tenantId, String id) {
        return this.db.sql("select * from s_ai.agent_approval where tenant_id = :tenant_id and id = :id")
                .bind("tenant_id", tenantId).bind("id", id).map((row, meta) -> approval(row)).one();
    }

    @Override
    public Flux<AgentApproval> findApprovals(String tenantId, String status, String projectId, int limit) {
        StringBuilder sql = new StringBuilder("select * from s_ai.agent_approval where tenant_id = :tenant_id");
        if (status != null) {
            sql.append(" and status = :status");
        }
        if (projectId != null) {
            sql.append(" and project_id = :project_id");
        }
        sql.append(" order by requested desc, id desc limit :limit");
        DatabaseClient.GenericExecuteSpec spec = this.db.sql(sql.toString()).bind("tenant_id", tenantId).bind("limit", limit);
        if (status != null) {
            spec = spec.bind("status", status);
        }
        if (projectId != null) {
            spec = spec.bind("project_id", projectId);
        }
        return spec.map((row, meta) -> approval(row)).all();
    }

    @Override
    public Mono<AgentApproval> transition(String tenantId, String id, String from, String to, String decidedBy, String comment, Instant at) {
        String set = "consumed".equals(to) ? "status = :to, consumed_at = :at" : "status = :to, decided_by = :decided_by, decided_at = :at, comment = :comment";
        DatabaseClient.GenericExecuteSpec spec = this.db.sql("update s_ai.agent_approval set " + set
                        + " where tenant_id = :tenant_id and id = :id and status = :from and expires > :at returning *")
                .bind("tenant_id", tenantId).bind("id", id).bind("from", from).bind("to", to).bind("at", utc(at));
        if (!"consumed".equals(to)) {
            spec = spec.bind("decided_by", fromOrEmpty(decidedBy, String.class)).bind("comment", fromOrEmpty(comment, String.class));
        }
        return spec.map((row, meta) -> approval(row)).one();
    }

    @Override
    public Mono<Void> recordOutcome(String tenantId, String id, int status) {
        return this.db.sql("update s_ai.agent_approval set outcome_status = :status where tenant_id = :tenant_id and id = :id")
                .bind("status", status).bind("tenant_id", tenantId).bind("id", id).then();
    }

    // --- fil des appels --------------------------------------------------------------------------

    @Override
    public Mono<Void> recordEvent(AgentEvent e) {
        return this.db.sql("""
                        insert into s_ai.agent_activity(id, tenant_id, principal_id, policy_id, operation_id, method, path, project_id,
                            outcome, status, reason, approval_id, created)
                        values (:id, :tenant_id, :principal_id, :policy_id, :operation_id, :method, :path, :project_id,
                            :outcome, :status, :reason, :approval_id, :created)""")
                .bind("id", e.id()).bind("tenant_id", e.tenantId()).bind("principal_id", e.principalId())
                .bind("policy_id", fromOrEmpty(e.policyId(), String.class)).bind("operation_id", fromOrEmpty(e.operationId(), String.class))
                .bind("method", e.method()).bind("path", e.path()).bind("project_id", fromOrEmpty(e.projectId(), String.class))
                .bind("outcome", e.outcome()).bind("status", e.status()).bind("reason", fromOrEmpty(e.reason(), String.class))
                .bind("approval_id", fromOrEmpty(e.approvalId(), String.class)).bind("created", utc(e.created()))
                .then();
    }

    private static AgentEvent event(Row row) {
        return new AgentEvent(row.get("id", String.class), row.get("tenant_id", String.class), row.get("principal_id", String.class),
                row.get("policy_id", String.class), row.get("operation_id", String.class), row.get("method", String.class),
                row.get("path", String.class), row.get("project_id", String.class), row.get("outcome", String.class),
                row.get("status", Integer.class), row.get("reason", String.class), row.get("approval_id", String.class), instant(row, "created"));
    }

    @Override
    public Flux<AgentEvent> findEvents(String tenantId, String principalId, String projectId, Instant since, int limit) {
        StringBuilder sql = new StringBuilder("select * from s_ai.agent_activity where tenant_id = :tenant_id and created >= :since");
        if (principalId != null) {
            sql.append(" and principal_id = :principal_id");
        }
        if (projectId != null) {
            sql.append(" and project_id = :project_id");
        }
        sql.append(" order by created desc, id desc limit :limit");
        DatabaseClient.GenericExecuteSpec spec = this.db.sql(sql.toString()).bind("tenant_id", tenantId).bind("since", utc(since)).bind("limit", limit);
        if (principalId != null) {
            spec = spec.bind("principal_id", principalId);
        }
        if (projectId != null) {
            spec = spec.bind("project_id", projectId);
        }
        return spec.map((row, meta) -> event(row)).all();
    }

    @Override
    public Mono<AgentEvent> findEvent(String tenantId, String id) {
        return this.db.sql("select * from s_ai.agent_activity where tenant_id = :tenant_id and id = :id")
                .bind("tenant_id", tenantId).bind("id", id).map((row, meta) -> event(row)).one();
    }

    @Override
    public Mono<Long> countAllowed(String tenantId, String principalId, Instant since) {
        return this.db.sql("""
                        select count(*) as n from s_ai.agent_activity where tenant_id = :tenant_id and principal_id = :principal_id
                          and created >= :since and outcome in ('allowed', 'approved_replay')""")
                .bind("tenant_id", tenantId).bind("principal_id", principalId).bind("since", utc(since))
                .map((row, meta) -> row.get("n", Long.class)).one().defaultIfEmpty(0L);
    }

    /** Lecture de rattachement seule, dans {@code s_iam}, comme {@code R2dbcSocialRepositoryAdapterImpl}. */
    @Override
    public Mono<Boolean> ownsPrincipal(String tenantId, String userId, String principalId) {
        return this.db.sql("""
                        select (select count(*) from s_iam.application a where a.tenant_id = :tenant_id and a.id = :principal and a.user_id = :user)
                             + (select count(*) from s_iam.role_assignment r where r.tenant_id = :tenant_id and r.principal_type = 'user'
                                  and r.principal_id = :user and r.resource_type in ('identity', 'application') and r.resource_id = :principal) as n""")
                .bind("tenant_id", tenantId).bind("principal", principalId).bind("user", userId)
                .map((row, meta) -> row.get("n", Long.class)).one().map(n -> n > 0).defaultIfEmpty(false);
    }

    @Override
    public Mono<String> principalName(String tenantId, String principalId) {
        return this.db.sql("""
                        select coalesce((select name from s_iam.identity where tenant_id = :tenant_id and id = :id),
                                        (select name from s_iam.application where tenant_id = :tenant_id and id = :id)) as name""")
                .bind("tenant_id", tenantId).bind("id", principalId)
                .map((row, meta) -> java.util.Optional.ofNullable(row.get("name", String.class))).one()
                .flatMap(Mono::justOrEmpty);
    }
}
