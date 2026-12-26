// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.storage.job.jdbc;

import graal.systems.core.NothingWrittenException;
import graal.systems.core.Tenant;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.Trigger;
import graal.systems.system.TriggerEvent;
import graal.systems.system.adapter.TriggerRepositoryAdapter;
import io.r2dbc.spi.Row;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.springframework.r2dbc.core.Parameter.fromOrEmpty;

/**
 * {@code s_system.run_trigger} and {@code s_system.run_trigger_event} (changelog
 * {@code job-updates-1.19-triggers}). Dates as {@code timestamptz} bound as UTC {@code OffsetDateTime}.
 * Every write that designates ONE trigger counts its rows: zero rows = explicit 404 (debt 29).
 */
@Service
public class R2dbcTriggerRepositoryAdapterImpl implements TriggerRepositoryAdapter {

    private final DatabaseClient databaseClient;

    @Autowired
    public R2dbcTriggerRepositoryAdapterImpl(DatabaseClient databaseClient) {
        this.databaseClient = databaseClient;
    }

    private static OffsetDateTime utc(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }

    private static Instant instant(Row row, String column) {
        OffsetDateTime value = row.get(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }

    private static String join(List<String> statuses) {
        return statuses == null || statuses.isEmpty() ? null : String.join(",", statuses);
    }

    static Trigger trigger(Row row) {
        Trigger t = new Trigger();
        t.setId(row.get("id", String.class));
        t.setProjectId(row.get("project_id", String.class));
        t.setName(row.get("name", String.class));
        t.setDescription(row.get("description", String.class));
        t.setEnabled(Boolean.TRUE.equals(row.get("enabled", Boolean.class)));
        t.setType(row.get("type", String.class));
        t.setTargetKind(row.get("target_kind", String.class));
        t.setTargetId(row.get("target_id", String.class));
        t.setInfrastructureId(row.get("infrastructure_id", String.class));
        t.setDeviceId(row.get("device_id", String.class));
        t.setSourceKind(row.get("source_kind", String.class));
        t.setSourceId(row.get("source_id", String.class));
        String statuses = row.get("statuses", String.class);
        t.setStatuses(StringUtils.isBlank(statuses) ? null : Arrays.asList(statuses.split(",")));
        t.setPrefix(row.get("prefix", String.class));
        t.setBaselined(Boolean.TRUE.equals(row.get("baselined", Boolean.class)));
        t.setBaselinedAll(Boolean.TRUE.equals(row.get("baselined_all", Boolean.class)));
        t.setOwner(row.get("owner", String.class));
        t.setCreated(instant(row, "created"));
        t.setUpdated(instant(row, "updated"));
        t.setLastFiredAt(instant(row, "last_fired_at"));
        return t;
    }

    private static TriggerEvent event(Row row) {
        return new TriggerEvent(row.get("trigger_id", String.class), row.get("event_key", String.class),
                row.get("tenant_id", String.class), row.get("status", String.class), row.get("run_id", String.class),
                row.get("detail", String.class), instant(row, "created"));
    }

    @Override
    public Mono<Trigger> create(Tenant tenant, Trigger trigger, String sealedSecret) {
        return this.databaseClient.sql("insert into s_system.run_trigger (id, tenant_id, project_id, name, description, enabled,"
                        + " type, target_kind, target_id, infrastructure_id, device_id, source_kind, source_id, statuses, prefix,"
                        + " secret, baselined, owner, created, updated) values (:id, :tenant_id, :project_id, :name, :description,"
                        + " :enabled, :type, :target_kind, :target_id, :infrastructure_id, :device_id, :source_kind, :source_id,"
                        + " :statuses, :prefix, :secret, false, :owner, :created, :created)")
                .bind("id", trigger.getId())
                .bind("tenant_id", tenant.getId())
                .bind("project_id", trigger.getProjectId())
                .bind("name", trigger.getName())
                .bind("description", fromOrEmpty(trigger.getDescription(), String.class))
                .bind("enabled", !Boolean.FALSE.equals(trigger.getEnabled()))
                .bind("type", trigger.getType())
                .bind("target_kind", trigger.getTargetKind())
                .bind("target_id", trigger.getTargetId())
                .bind("infrastructure_id", fromOrEmpty(trigger.getInfrastructureId(), String.class))
                .bind("device_id", fromOrEmpty(trigger.getDeviceId(), String.class))
                .bind("source_kind", fromOrEmpty(trigger.getSourceKind(), String.class))
                .bind("source_id", fromOrEmpty(trigger.getSourceId(), String.class))
                .bind("statuses", fromOrEmpty(join(trigger.getStatuses()), String.class))
                .bind("prefix", fromOrEmpty(trigger.getPrefix(), String.class))
                .bind("secret", fromOrEmpty(sealedSecret, String.class))
                .bind("owner", fromOrEmpty(trigger.getOwner(), String.class))
                .bind("created", utc(trigger.getCreated()))
                .then()
                .then(find(tenant, trigger.getId()));
    }

    /** The row as it was, not the caller's copy: a round may have marked the baseline since that copy was read. */
    private static final String SAME_SOURCE = " and source_id is not distinct from :source_id and prefix is not distinct from :prefix";

    @Override
    public Mono<Trigger> update(Tenant tenant, Trigger trigger) {
        return this.databaseClient.sql("update s_system.run_trigger set name = :name, description = :description, enabled = :enabled,"
                        + " target_kind = :target_kind, target_id = :target_id, infrastructure_id = :infrastructure_id,"
                        + " device_id = :device_id, source_kind = :source_kind, source_id = :source_id, statuses = :statuses,"
                        + " prefix = :prefix, baselined = baselined" + SAME_SOURCE + ", baselined_all = baselined_all" + SAME_SOURCE + ","
                        + " updated = :updated where tenant_id = :tenant_id and id = :id")
                .bind("name", trigger.getName())
                .bind("description", fromOrEmpty(trigger.getDescription(), String.class))
                .bind("enabled", !Boolean.FALSE.equals(trigger.getEnabled()))
                .bind("target_kind", trigger.getTargetKind())
                .bind("target_id", trigger.getTargetId())
                .bind("infrastructure_id", fromOrEmpty(trigger.getInfrastructureId(), String.class))
                .bind("device_id", fromOrEmpty(trigger.getDeviceId(), String.class))
                .bind("source_kind", fromOrEmpty(trigger.getSourceKind(), String.class))
                .bind("source_id", fromOrEmpty(trigger.getSourceId(), String.class))
                .bind("statuses", fromOrEmpty(join(trigger.getStatuses()), String.class))
                .bind("prefix", fromOrEmpty(trigger.getPrefix(), String.class))
                .bind("updated", utc(trigger.getUpdated()))
                .bind("tenant_id", tenant.getId())
                .bind("id", trigger.getId())
                .fetch().rowsUpdated()
                .flatMap(NothingWrittenException.atLeastOne(trigger, () -> StandardErrorCodes.TRIGGER_NOT_FOUND.getError(trigger.getId())))
                .then(find(tenant, trigger.getId()));
    }

    @Override
    public Mono<Void> updateSecret(Tenant tenant, String triggerId, String sealedSecret, Instant now) {
        return this.databaseClient.sql("update s_system.run_trigger set secret = :secret, updated = :now where tenant_id = :tenant_id and id = :id")
                .bind("secret", sealedSecret)
                .bind("now", utc(now))
                .bind("tenant_id", tenant.getId())
                .bind("id", triggerId)
                .fetch().rowsUpdated()
                .flatMap(NothingWrittenException.atLeastOne(() -> StandardErrorCodes.TRIGGER_NOT_FOUND.getError(triggerId)));
    }

    @Override
    public Mono<Void> markBaselined(String tenantId, Trigger scanned, Instant now) {
        return this.databaseClient.sql("update s_system.run_trigger set baselined = true, baselined_all = true, updated = :now"
                        + " where tenant_id = :tenant_id and id = :id and source_id = :source_id and coalesce(prefix, '') = :prefix")
                .bind("now", utc(now))
                .bind("tenant_id", tenantId)
                .bind("id", scanned.getId())
                .bind("source_id", scanned.getSourceId())
                .bind("prefix", StringUtils.defaultString(scanned.getPrefix()))
                .then();
    }

    @Override
    public Mono<Instant> lastBaseline(String tenantId, String triggerId) {
        return this.databaseClient.sql("select created from s_system.run_trigger_event where tenant_id = :tenant_id and trigger_id = :trigger_id"
                        + " and status = :status order by created desc limit 1")
                .bind("tenant_id", tenantId)
                .bind("trigger_id", triggerId)
                .bind("status", TriggerEvent.BASELINE)
                .map((row, meta) -> instant(row, "created"))
                .one();
    }

    @Override
    public Mono<Boolean> isUnchanged(String tenantId, Trigger read) {
        return this.databaseClient.sql("select id from s_system.run_trigger where tenant_id = :tenant_id and id = :id and enabled and updated = :updated")
                .bind("tenant_id", tenantId)
                .bind("id", read.getId())
                .bind("updated", utc(read.getUpdated()))
                .map((row, meta) -> true)
                .one()
                .defaultIfEmpty(false);
    }

    @Override
    public Mono<Void> delete(Tenant tenant, String triggerId) {
        return this.databaseClient.sql("delete from s_system.run_trigger where tenant_id = :tenant_id and id = :id")
                .bind("tenant_id", tenant.getId())
                .bind("id", triggerId)
                .fetch().rowsUpdated()
                .flatMap(NothingWrittenException.atLeastOne(() -> StandardErrorCodes.TRIGGER_NOT_FOUND.getError(triggerId)));
    }

    @Override
    public Mono<Trigger> find(Tenant tenant, String triggerId) {
        return this.databaseClient.sql("select * from s_system.run_trigger where tenant_id = :tenant_id and id = :id")
                .bind("tenant_id", tenant.getId())
                .bind("id", triggerId)
                .map((row, meta) -> trigger(row))
                .one();
    }

    @Override
    public Mono<TenantTrigger> findAnyTenant(String triggerId) {
        return this.databaseClient.sql("select * from s_system.run_trigger where id = :id")
                .bind("id", triggerId)
                .map((row, meta) -> new TenantTrigger(row.get("tenant_id", String.class), trigger(row)))
                .one();
    }

    @Override
    public Flux<Trigger> findByProject(Tenant tenant, String projectId) {
        return this.databaseClient.sql("select * from s_system.run_trigger where tenant_id = :tenant_id and project_id = :project_id order by created desc")
                .bind("tenant_id", tenant.getId())
                .bind("project_id", projectId)
                .map((row, meta) -> trigger(row))
                .all();
    }

    @Override
    public Flux<Trigger> findBySource(Tenant tenant, String type, String sourceKind, String sourceId) {
        return this.databaseClient.sql("select * from s_system.run_trigger where tenant_id = :tenant_id and type = :type"
                        + " and source_kind = :source_kind and source_id = :source_id and enabled")
                .bind("tenant_id", tenant.getId())
                .bind("type", type)
                .bind("source_kind", sourceKind)
                .bind("source_id", sourceId)
                .map((row, meta) -> trigger(row))
                .all();
    }

    @Override
    public Flux<TenantTrigger> findEnabled(String type, String afterId, int limit) {
        return this.databaseClient.sql("select * from s_system.run_trigger where type = :type and enabled and id > :after_id order by id limit :limit")
                .bind("type", type)
                .bind("after_id", afterId)
                .bind("limit", limit)
                .map((row, meta) -> new TenantTrigger(row.get("tenant_id", String.class), trigger(row)))
                .all();
    }

    @Override
    public Mono<String> sealedSecret(String tenantId, String triggerId) {
        return this.databaseClient.sql("select secret from s_system.run_trigger where tenant_id = :tenant_id and id = :id and secret is not null")
                .bind("tenant_id", tenantId)
                .bind("id", triggerId)
                .map((row, meta) -> row.get("secret", String.class))
                .one();
    }

    @Override
    public Mono<Boolean> remember(TriggerEvent event) {
        return this.databaseClient.sql("insert into s_system.run_trigger_event (trigger_id, event_key, tenant_id, status, run_id, detail, created)"
                        + " values (:trigger_id, :event_key, :tenant_id, :status, :run_id, :detail, :created)"
                        + " on conflict (trigger_id, event_key) do nothing")
                .bind("trigger_id", event.triggerId())
                .bind("event_key", event.eventKey())
                .bind("tenant_id", event.tenantId())
                .bind("status", event.status())
                .bind("run_id", fromOrEmpty(event.runId(), String.class))
                .bind("detail", fromOrEmpty(event.detail(), String.class))
                .bind("created", utc(event.created()))
                .fetch().rowsUpdated()
                .map(rows -> rows > 0);
    }

    @Override
    public Mono<Set<String>> knownEvents(String tenantId, String triggerId, List<String> eventKeys) {
        return this.databaseClient.sql("select event_key from s_system.run_trigger_event where tenant_id = :tenant_id and trigger_id = :trigger_id"
                        + " and event_key = any(:event_keys)")
                .bind("tenant_id", tenantId)
                .bind("trigger_id", triggerId)
                .bind("event_keys", eventKeys.toArray(String[]::new))
                .map((row, meta) -> row.get("event_key", String.class))
                .all()
                .collect(Collectors.toSet());
    }

    @Override
    public Mono<Void> rememberAll(String tenantId, String triggerId, List<String> eventKeys, String status, Instant created) {
        return this.databaseClient.sql("insert into s_system.run_trigger_event (trigger_id, event_key, tenant_id, status, created)"
                        + " select :trigger_id, k, :tenant_id, :status, :created from unnest(:event_keys) as k"
                        + " on conflict (trigger_id, event_key) do nothing")
                .bind("trigger_id", triggerId)
                .bind("event_keys", eventKeys.toArray(String[]::new))
                .bind("tenant_id", tenantId)
                .bind("status", status)
                .bind("created", utc(created))
                .then();
    }

    @Override
    public Mono<Void> reportSensorFailure(TriggerEvent failure) {
        return deleteSensorRows(failure.tenantId(), failure.triggerId(), failure.eventKey())
                .then(this.databaseClient.sql("insert into s_system.run_trigger_event (trigger_id, event_key, tenant_id, status, detail, created)"
                                + " values (:trigger_id, :event_key, :tenant_id, :status, :detail, :created)"
                                + " on conflict (trigger_id, event_key) do update set detail = excluded.detail, created = excluded.created")
                        .bind("trigger_id", failure.triggerId())
                        .bind("event_key", failure.eventKey())
                        .bind("tenant_id", failure.tenantId())
                        .bind("status", failure.status())
                        .bind("detail", failure.detail())
                        .bind("created", utc(failure.created()))
                        .then());
    }

    @Override
    public Mono<Void> clearSensorFailure(String tenantId, String triggerId) {
        return deleteSensorRows(tenantId, triggerId, "");
    }

    /** Every sensor row of the trigger except {@code kept}. */
    private Mono<Void> deleteSensorRows(String tenantId, String triggerId, String kept) {
        return this.databaseClient.sql("delete from s_system.run_trigger_event where tenant_id = :tenant_id and trigger_id = :trigger_id"
                        + " and starts_with(event_key, :prefix) and event_key <> :kept")
                .bind("tenant_id", tenantId)
                .bind("trigger_id", triggerId)
                .bind("prefix", TriggerEvent.SENSOR_PREFIX)
                .bind("kept", kept)
                .then();
    }

    @Override
    public Mono<Void> markEvent(String triggerId, String eventKey, String status, String runId, String detail, Instant now) {
        Mono<Void> event = this.databaseClient.sql("update s_system.run_trigger_event set status = :status, run_id = :run_id, detail = :detail"
                        + " where trigger_id = :trigger_id and event_key = :event_key")
                .bind("status", status)
                .bind("run_id", fromOrEmpty(runId, String.class))
                .bind("detail", fromOrEmpty(detail, String.class))
                .bind("trigger_id", triggerId)
                .bind("event_key", eventKey)
                .then();
        Mono<Void> fired = TriggerEvent.FIRED.equals(status)
                ? this.databaseClient.sql("update s_system.run_trigger set last_fired_at = :now where id = :id")
                .bind("now", utc(now))
                .bind("id", triggerId)
                .then()
                : Mono.empty();
        return event.then(fired);
    }

    @Override
    public Flux<TriggerEvent> events(String tenantId, String triggerId, int limit) {
        return this.databaseClient.sql("select * from s_system.run_trigger_event where tenant_id = :tenant_id and trigger_id = :trigger_id"
                        + " and status <> 'baseline' order by created desc limit :limit")
                .bind("tenant_id", tenantId)
                .bind("trigger_id", triggerId)
                .bind("limit", limit)
                .map((row, meta) -> event(row))
                .all();
    }
}
