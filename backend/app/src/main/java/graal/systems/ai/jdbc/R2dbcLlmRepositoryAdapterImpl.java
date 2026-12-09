package graal.systems.ai.jdbc;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.ai.AiException;
import graal.systems.ai.LlmBudget;
import graal.systems.ai.LlmConsumption;
import graal.systems.ai.LlmKey;
import graal.systems.ai.LlmModel;
import graal.systems.ai.LlmProvider;
import graal.systems.ai.LlmUsage;
import graal.systems.ai.adapter.LlmRepositoryAdapter;
import io.r2dbc.spi.Row;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;

import static org.springframework.r2dbc.core.Parameter.fromOrEmpty;

/**
 * Le stockage de la passerelle, schéma {@code s_ai} ({@code db.changelog-ai-init.xml}). Chaque requête
 * est bornée au locataire ; chaque écriture qui désigne une ligne compte ses lignes (dette 29 de
 * {@code backend/CLAUDE.md}).
 */
@Service
public class R2dbcLlmRepositoryAdapterImpl implements LlmRepositoryAdapter {

    private final DatabaseClient db;

    public R2dbcLlmRepositoryAdapterImpl(DatabaseClient db) {
        this.db = db;
    }

    static OffsetDateTime utc(Instant instant) {
        return instant == null ? null : OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    static Instant instant(Row row, String column) {
        OffsetDateTime value = row.get(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }

    /** Un nom déjà pris chez le locataire : 409 nommé, pas un 500 de contrainte. */
    private static <T> Mono<T> duplicate(Throwable e, String what) {
        if (e instanceof DataIntegrityViolationException) {
            return Mono.error(AiException.conflict("ALREADY_EXISTS", what + " already exists with this name"));
        }
        return Mono.error(e);
    }

    // --- fournisseurs ----------------------------------------------------------------------------

    private static LlmProvider provider(Row row) {
        return new LlmProvider(row.get("id", String.class), row.get("tenant_id", String.class), row.get("name", String.class),
                row.get("kind", String.class), row.get("base_url", String.class), row.get("api_key", String.class),
                Boolean.TRUE.equals(row.get("enabled", Boolean.class)), row.get("description", String.class),
                instant(row, "created"), instant(row, "updated"), false);
    }

    @Override
    public Flux<LlmProvider> findProviders(String tenantId) {
        return this.db.sql("select * from s_ai.llm_provider where tenant_id = :tenant_id order by name")
                .bind("tenant_id", tenantId)
                .map((row, meta) -> provider(row)).all();
    }

    @Override
    public Mono<LlmProvider> findProvider(String tenantId, String id) {
        return this.db.sql("select * from s_ai.llm_provider where tenant_id = :tenant_id and id = :id")
                .bind("tenant_id", tenantId).bind("id", id)
                .map((row, meta) -> provider(row)).one();
    }

    @Override
    public Mono<LlmProvider> createProvider(LlmProvider p) {
        return this.db.sql("""
                        insert into s_ai.llm_provider(id, tenant_id, name, kind, base_url, api_key, enabled, description, created, updated)
                        values (:id, :tenant_id, :name, :kind, :base_url, :api_key, :enabled, :description, :created, :updated)""")
                .bind("id", p.id()).bind("tenant_id", p.tenantId()).bind("name", p.name()).bind("kind", p.kind())
                .bind("base_url", p.baseUrl()).bind("api_key", fromOrEmpty(p.apiKey(), String.class))
                .bind("enabled", p.enabled()).bind("description", fromOrEmpty(p.description(), String.class))
                .bind("created", utc(p.created())).bind("updated", utc(p.updated()))
                .fetch().rowsUpdated()
                .thenReturn(p)
                .onErrorResume(e -> duplicate(e, "A provider"));
    }

    @Override
    public Mono<LlmProvider> updateProvider(LlmProvider p) {
        return this.db.sql("""
                        update s_ai.llm_provider set name = :name, kind = :kind, base_url = :base_url, api_key = :api_key,
                            enabled = :enabled, description = :description, updated = :updated
                        where tenant_id = :tenant_id and id = :id""")
                .bind("id", p.id()).bind("tenant_id", p.tenantId()).bind("name", p.name()).bind("kind", p.kind())
                .bind("base_url", p.baseUrl()).bind("api_key", fromOrEmpty(p.apiKey(), String.class))
                .bind("enabled", p.enabled()).bind("description", fromOrEmpty(p.description(), String.class))
                .bind("updated", utc(p.updated()))
                .fetch().rowsUpdated()
                .flatMap(n -> n == 0
                        ? Mono.<LlmProvider>error(AiException.notFound("PROVIDER_NOT_FOUND", "Provider " + p.id() + " does not exist"))
                        : Mono.just(p))
                .onErrorResume(e -> e instanceof AiException ? Mono.error(e) : duplicate(e, "A provider"));
    }

    @Override
    public Mono<Boolean> deleteProvider(String tenantId, String id) {
        return this.db.sql("delete from s_ai.llm_model where tenant_id = :tenant_id and provider_id = :id")
                .bind("tenant_id", tenantId).bind("id", id)
                .fetch().rowsUpdated()
                .then(this.db.sql("delete from s_ai.llm_provider where tenant_id = :tenant_id and id = :id")
                        .bind("tenant_id", tenantId).bind("id", id)
                        .fetch().rowsUpdated())
                .map(n -> n > 0);
    }

    // --- modèles ---------------------------------------------------------------------------------

    private static LlmModel model(Row row) {
        return new LlmModel(row.get("id", String.class), row.get("tenant_id", String.class), row.get("provider_id", String.class),
                row.get("name", String.class), row.get("upstream_model", String.class), row.get("capability", String.class),
                row.get("context_window", Integer.class), Boolean.TRUE.equals(row.get("enabled", Boolean.class)),
                instant(row, "created"), instant(row, "updated"), false);
    }

    @Override
    public Flux<LlmModel> findModels(String tenantId) {
        return this.db.sql("select * from s_ai.llm_model where tenant_id = :tenant_id order by name")
                .bind("tenant_id", tenantId)
                .map((row, meta) -> model(row)).all();
    }

    @Override
    public Mono<LlmModel> findModel(String tenantId, String id) {
        return this.db.sql("select * from s_ai.llm_model where tenant_id = :tenant_id and id = :id")
                .bind("tenant_id", tenantId).bind("id", id)
                .map((row, meta) -> model(row)).one();
    }

    @Override
    public Mono<LlmModel> findModelByName(String tenantId, String name) {
        return this.db.sql("select * from s_ai.llm_model where tenant_id = :tenant_id and name = :name")
                .bind("tenant_id", tenantId).bind("name", name)
                .map((row, meta) -> model(row)).one();
    }

    @Override
    public Mono<LlmModel> createModel(LlmModel m) {
        return this.db.sql("""
                        insert into s_ai.llm_model(id, tenant_id, provider_id, name, upstream_model, capability, context_window, enabled, created, updated)
                        values (:id, :tenant_id, :provider_id, :name, :upstream_model, :capability, :context_window, :enabled, :created, :updated)""")
                .bind("id", m.id()).bind("tenant_id", m.tenantId()).bind("provider_id", m.providerId()).bind("name", m.name())
                .bind("upstream_model", m.upstreamModel()).bind("capability", m.capability())
                .bind("context_window", fromOrEmpty(m.contextWindow(), Integer.class)).bind("enabled", m.enabled())
                .bind("created", utc(m.created())).bind("updated", utc(m.updated()))
                .fetch().rowsUpdated()
                .thenReturn(m)
                .onErrorResume(e -> duplicate(e, "A model"));
    }

    @Override
    public Mono<LlmModel> updateModel(LlmModel m) {
        return this.db.sql("""
                        update s_ai.llm_model set provider_id = :provider_id, name = :name, upstream_model = :upstream_model,
                            capability = :capability, context_window = :context_window, enabled = :enabled, updated = :updated
                        where tenant_id = :tenant_id and id = :id""")
                .bind("id", m.id()).bind("tenant_id", m.tenantId()).bind("provider_id", m.providerId()).bind("name", m.name())
                .bind("upstream_model", m.upstreamModel()).bind("capability", m.capability())
                .bind("context_window", fromOrEmpty(m.contextWindow(), Integer.class)).bind("enabled", m.enabled())
                .bind("updated", utc(m.updated()))
                .fetch().rowsUpdated()
                .flatMap(n -> n == 0
                        ? Mono.<LlmModel>error(AiException.notFound("MODEL_NOT_FOUND", "Model " + m.id() + " does not exist"))
                        : Mono.just(m))
                .onErrorResume(e -> e instanceof AiException ? Mono.error(e) : duplicate(e, "A model"));
    }

    @Override
    public Mono<Boolean> deleteModel(String tenantId, String id) {
        return this.db.sql("delete from s_ai.llm_model where tenant_id = :tenant_id and id = :id")
                .bind("tenant_id", tenantId).bind("id", id)
                .fetch().rowsUpdated().map(n -> n > 0);
    }

    // --- clés ------------------------------------------------------------------------------------

    private static LlmKey key(Row row) {
        return new LlmKey(row.get("id", String.class), row.get("tenant_id", String.class), row.get("project_id", String.class),
                row.get("name", String.class), row.get("secret_hash", String.class), row.get("last_four", String.class),
                row.get("created_by", String.class), instant(row, "created"), instant(row, "expires"),
                instant(row, "revoked"), instant(row, "last_used"));
    }

    @Override
    public Flux<LlmKey> findKeys(String tenantId, String projectId) {
        if (projectId == null) {
            return this.db.sql("select * from s_ai.llm_key where tenant_id = :tenant_id order by created desc")
                    .bind("tenant_id", tenantId)
                    .map((row, meta) -> key(row)).all();
        }
        return this.db.sql("select * from s_ai.llm_key where tenant_id = :tenant_id and project_id = :project_id order by created desc")
                .bind("tenant_id", tenantId).bind("project_id", projectId)
                .map((row, meta) -> key(row)).all();
    }

    @Override
    public Mono<LlmKey> findKey(String tenantId, String id) {
        return this.db.sql("select * from s_ai.llm_key where tenant_id = :tenant_id and id = :id")
                .bind("tenant_id", tenantId).bind("id", id)
                .map((row, meta) -> key(row)).one();
    }

    @Override
    public Mono<LlmKey> createKey(LlmKey k) {
        return this.db.sql("""
                        insert into s_ai.llm_key(id, tenant_id, project_id, name, secret_hash, last_four, created_by, created, expires)
                        values (:id, :tenant_id, :project_id, :name, :secret_hash, :last_four, :created_by, :created, :expires)""")
                .bind("id", k.id()).bind("tenant_id", k.tenantId()).bind("project_id", k.projectId()).bind("name", k.name())
                .bind("secret_hash", k.secretHash()).bind("last_four", k.lastFour())
                .bind("created_by", fromOrEmpty(k.createdBy(), String.class)).bind("created", utc(k.created()))
                .bind("expires", fromOrEmpty(utc(k.expires()), OffsetDateTime.class))
                .fetch().rowsUpdated()
                .thenReturn(k);
    }

    @Override
    public Mono<Boolean> revokeKey(String tenantId, String id, Instant at) {
        return this.db.sql("update s_ai.llm_key set revoked = coalesce(revoked, :at) where tenant_id = :tenant_id and id = :id")
                .bind("tenant_id", tenantId).bind("id", id).bind("at", utc(at))
                .fetch().rowsUpdated().map(n -> n > 0);
    }

    @Override
    public Mono<Void> touchKey(String tenantId, String id, Instant at) {
        return this.db.sql("update s_ai.llm_key set last_used = :at where tenant_id = :tenant_id and id = :id")
                .bind("tenant_id", tenantId).bind("id", id).bind("at", utc(at))
                .then();
    }

    // --- budgets et consommation -----------------------------------------------------------------

    private static LlmBudget budget(Row row) {
        return new LlmBudget(row.get("tenant_id", String.class), row.get("project_id", String.class), row.get("period", String.class),
                row.get("token_limit", Long.class), Boolean.TRUE.equals(row.get("pii_masking", Boolean.class)), instant(row, "updated"));
    }

    @Override
    public Flux<LlmBudget> findBudgets(String tenantId) {
        return this.db.sql("select * from s_ai.llm_budget where tenant_id = :tenant_id order by project_id")
                .bind("tenant_id", tenantId)
                .map((row, meta) -> budget(row)).all();
    }

    @Override
    public Mono<LlmBudget> findBudget(String tenantId, String projectId) {
        return this.db.sql("select * from s_ai.llm_budget where tenant_id = :tenant_id and project_id = :project_id")
                .bind("tenant_id", tenantId).bind("project_id", projectId)
                .map((row, meta) -> budget(row)).one();
    }

    @Override
    public Mono<LlmBudget> saveBudget(LlmBudget b) {
        return this.db.sql("""
                        insert into s_ai.llm_budget(tenant_id, project_id, period, token_limit, pii_masking, updated)
                        values (:tenant_id, :project_id, :period, :token_limit, :pii_masking, :updated)
                        on conflict (tenant_id, project_id) do update set period = excluded.period,
                            token_limit = excluded.token_limit, pii_masking = excluded.pii_masking, updated = excluded.updated""")
                .bind("tenant_id", b.tenantId()).bind("project_id", b.projectId()).bind("period", b.period())
                .bind("token_limit", b.tokenLimit()).bind("pii_masking", b.piiMasking()).bind("updated", utc(b.updated()))
                .fetch().rowsUpdated()
                .thenReturn(b);
    }

    @Override
    public Mono<Boolean> deleteBudget(String tenantId, String projectId) {
        return this.db.sql("delete from s_ai.llm_budget where tenant_id = :tenant_id and project_id = :project_id")
                .bind("tenant_id", tenantId).bind("project_id", projectId)
                .fetch().rowsUpdated().map(n -> n > 0);
    }

    @Override
    public Mono<LlmConsumption> reserve(String tenantId, String projectId, String period, Instant windowStart,
                                        Instant windowEnd, long limit, long tokens) {
        Mono<Void> ensure = this.db.sql("""
                        insert into s_ai.llm_consumption(tenant_id, project_id, window_start, used, reserved)
                        values (:tenant_id, :project_id, :window_start, 0, 0) on conflict do nothing""")
                .bind("tenant_id", tenantId).bind("project_id", projectId).bind("window_start", utc(windowStart))
                .then();
        Mono<LlmConsumption> take = this.db.sql("""
                        update s_ai.llm_consumption set reserved = reserved + :tokens
                        where tenant_id = :tenant_id and project_id = :project_id and window_start = :window_start
                          and used + reserved + :tokens <= :limit
                        returning used, reserved""")
                .bind("tenant_id", tenantId).bind("project_id", projectId).bind("window_start", utc(windowStart))
                .bind("tokens", tokens).bind("limit", limit)
                .map((row, meta) -> new LlmConsumption(projectId, period, windowStart, windowEnd,
                        row.get("used", Long.class), row.get("reserved", Long.class), limit))
                .one();
        return ensure.then(take);
    }

    @Override
    public Mono<Void> settle(String tenantId, String projectId, Instant windowStart, long reserved, long actual) {
        return this.db.sql("""
                        update s_ai.llm_consumption set reserved = greatest(reserved - :reserved, 0), used = used + :actual
                        where tenant_id = :tenant_id and project_id = :project_id and window_start = :window_start""")
                .bind("tenant_id", tenantId).bind("project_id", projectId).bind("window_start", utc(windowStart))
                .bind("reserved", reserved).bind("actual", Math.max(0, actual))
                .then();
    }

    @Override
    public Mono<LlmConsumption> consumption(String tenantId, String projectId, String period, Instant windowStart,
                                            Instant windowEnd, long limit) {
        return this.db.sql("select used, reserved from s_ai.llm_consumption where tenant_id = :tenant_id and project_id = :project_id and window_start = :window_start")
                .bind("tenant_id", tenantId).bind("project_id", projectId).bind("window_start", utc(windowStart))
                .map((row, meta) -> new LlmConsumption(projectId, period, windowStart, windowEnd,
                        row.get("used", Long.class), row.get("reserved", Long.class), limit))
                .one()
                .defaultIfEmpty(new LlmConsumption(projectId, period, windowStart, windowEnd, 0, 0, limit));
    }

    // --- journal d'usage -------------------------------------------------------------------------

    @Override
    public Mono<Void> recordUsage(LlmUsage u) {
        return this.db.sql("""
                        insert into s_ai.llm_usage(id, tenant_id, project_id, key_id, principal_type, principal_id, model, operation,
                            prompt_tokens, completion_tokens, latency_ms, status, error_code, pii_masked, created)
                        values (:id, :tenant_id, :project_id, :key_id, :principal_type, :principal_id, :model, :operation,
                            :prompt_tokens, :completion_tokens, :latency_ms, :status, :error_code, :pii_masked, :created)""")
                .bind("id", u.id()).bind("tenant_id", u.tenantId()).bind("project_id", u.projectId())
                .bind("key_id", fromOrEmpty(u.keyId(), String.class))
                .bind("principal_type", fromOrEmpty(u.principalType(), String.class))
                .bind("principal_id", fromOrEmpty(u.principalId(), String.class))
                .bind("model", u.model()).bind("operation", u.operation())
                .bind("prompt_tokens", u.promptTokens()).bind("completion_tokens", u.completionTokens())
                .bind("latency_ms", u.latencyMs()).bind("status", u.status())
                .bind("error_code", fromOrEmpty(u.errorCode(), String.class)).bind("pii_masked", u.piiMasked())
                .bind("created", utc(u.created()))
                .then();
    }

    private static LlmUsage usage(Row row) {
        return new LlmUsage(row.get("id", String.class), row.get("tenant_id", String.class), row.get("project_id", String.class),
                row.get("key_id", String.class), row.get("principal_type", String.class), row.get("principal_id", String.class),
                row.get("model", String.class), row.get("operation", String.class),
                row.get("prompt_tokens", Integer.class), row.get("completion_tokens", Integer.class),
                row.get("latency_ms", Long.class), row.get("status", Integer.class), row.get("error_code", String.class),
                row.get("pii_masked", Integer.class), instant(row, "created"));
    }

    @Override
    public Flux<LlmUsage> findUsages(String tenantId, String projectId, Instant since, int limit) {
        String where = projectId == null ? "" : " and project_id = :project_id";
        DatabaseClient.GenericExecuteSpec spec = this.db.sql("select * from s_ai.llm_usage where tenant_id = :tenant_id and created >= :since"
                        + where + " order by created desc, id desc limit :limit")
                .bind("tenant_id", tenantId).bind("since", utc(since)).bind("limit", limit);
        if (projectId != null) {
            spec = spec.bind("project_id", projectId);
        }
        return spec.map((row, meta) -> usage(row)).all();
    }

    // --- rattachement ----------------------------------------------------------------------------

    /** Lecture d'existence seule dans {@code s_system.project}, comme {@code R2dbcSocialRepositoryAdapterImpl}. */
    @Override
    public Mono<Boolean> projectExists(String tenantId, String projectId) {
        return this.db.sql("select count(*) as n from s_system.project where tenant_id = :tenant_id and id = :id")
                .bind("tenant_id", tenantId).bind("id", projectId)
                .map((row, meta) -> row.get("n", Long.class))
                .one()
                .map(n -> n > 0)
                .defaultIfEmpty(false);
    }
}
