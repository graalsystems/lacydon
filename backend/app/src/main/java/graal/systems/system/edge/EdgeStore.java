package graal.systems.system.edge;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import io.r2dbc.spi.Row;
import org.springframework.r2dbc.core.DatabaseClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

import static org.springframework.r2dbc.core.Parameter.fromOrEmpty;

/**
 * The edge {@code s_system} tables (changelog {@code job-updates-1.20-edge}): outbox,
 * event idempotence, sent logs, wanted services, enrollment codes, presence.
 *
 * <p>Every write that must be UNIQUE with two replicas is made so by the database, in ONE statement:
 * {@code FOR UPDATE SKIP LOCKED} + lease for publication, primary key for idempotence,
 * {@code DELETE … RETURNING} for the single-use code, a CTE for the generation of the desired state.</p>
 */
public class EdgeStore {

    public static final String QUEUED = "queued";
    public static final String SENT = "sent";
    public static final String EXPIRED = "expired";
    /** A {@code run} command withdrawn before its publication (the run was killed): never sent. */
    public static final String WITHDRAWN = "withdrawn";

    private final DatabaseClient db;

    public EdgeStore(DatabaseClient db) {
        this.db = db;
    }

    static OffsetDateTime utc(Instant instant) {
        return instant == null ? null : instant.atOffset(ZoneOffset.UTC);
    }

    private static Instant instant(Row row, String column) {
        OffsetDateTime value = row.get(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }

    // ── outbox ───────────────────────────────────────────────────────────────────────────

    /** A row of {@code s_system.device_message} as the publisher publishes it. */
    public record Outgoing(String id, String tenantId, String deviceId, String kind, String runId, String jobId,
                           String payload, Instant notAfter, int attempts, Instant created) {
    }

    public Mono<Void> enqueue(Outgoing message, Instant availableAt, Instant now) {
        return this.db.sql("""
                        insert into s_system.device_message
                            (id, tenant_id, device_id, kind, run_id, job_id, payload, not_after, state, attempts, available_at, created, updated)
                        values (:id, :tenant_id, :device_id, :kind, :run_id, :job_id, :payload, :not_after, 'queued', 0, :available_at, :now, :now)
                        """)
                .bind("id", message.id())
                .bind("tenant_id", message.tenantId())
                .bind("device_id", message.deviceId())
                .bind("kind", message.kind())
                .bind("run_id", fromOrEmpty(message.runId(), String.class))
                .bind("job_id", fromOrEmpty(message.jobId(), String.class))
                .bind("payload", fromOrEmpty(message.payload(), String.class))
                .bind("not_after", fromOrEmpty(utc(message.notAfter()), OffsetDateTime.class))
                .bind("available_at", utc(availableAt))
                .bind("now", utc(now))
                .then();
    }

    /** The run is written: its held commands go out right away. */
    public Mono<Long> release(String tenantId, String runId, Instant now) {
        return this.db.sql("update s_system.device_message set available_at = :now, updated = :now"
                        + " where tenant_id = :tenant_id and run_id = :run_id and state = 'queued' and available_at > :now")
                .bind("now", utc(now))
                .bind("tenant_id", tenantId)
                .bind("run_id", runId)
                .fetch().rowsUpdated();
    }

    /**
     * Takes at most {@code limit} commands to publish, for {@code lease}: ONE replica only sees them
     * ({@code FOR UPDATE SKIP LOCKED}, then the lease). A command of a device that has another command
     * in flight at another replica waits (a device's order is preserved, §2). An expired
     * {@code run} command is no longer published: {@link #expireUnacknowledged} closes it.
     */
    public Mono<List<Outgoing>> claim(Instant now, java.time.Duration lease, int limit) {
        return this.db.sql("""
                        update s_system.device_message m
                           set lease_until = :lease_until, attempts = m.attempts + 1, updated = :now
                         where m.id in (
                               select c.id from s_system.device_message c
                                where c.state = 'queued' and c.available_at <= :now
                                  and (c.lease_until is null or c.lease_until < :now)
                                  and (c.not_after is null or c.not_after > :now)
                                  -- Debt 61: nothing is sent to a deleted device (command requeued after its revocation).
                                  and exists (select 1 from s_system.device d where d.id = c.device_id)
                                  and not exists (select 1 from s_system.device_message o
                                                   where o.device_id = c.device_id and o.state = 'queued'
                                                     and o.lease_until >= :now)
                                order by c.created, c.id
                                limit :limit
                                for update of c skip locked)
                        returning m.id, m.tenant_id, m.device_id, m.kind, m.run_id, m.job_id, m.payload, m.not_after, m.attempts, m.created
                        """)
                .bind("lease_until", utc(now.plus(lease)))
                .bind("now", utc(now))
                .bind("limit", limit)
                .map((row, meta) -> new Outgoing(row.get("id", String.class), row.get("tenant_id", String.class),
                        row.get("device_id", String.class), row.get("kind", String.class), row.get("run_id", String.class),
                        row.get("job_id", String.class), row.get("payload", String.class), instant(row, "not_after"),
                        row.get("attempts", Integer.class) == null ? 0 : row.get("attempts", Integer.class), instant(row, "created")))
                .all()
                .collectList()
                .map(list -> {
                    List<Outgoing> sorted = new ArrayList<>(list);
                    sorted.sort(Comparator.comparing(Outgoing::created, Comparator.nullsLast(Comparator.naturalOrder()))
                            .thenComparing(Outgoing::id));
                    return sorted;
                });
    }

    public Mono<Long> markSent(String id, Instant now) {
        return this.db.sql("update s_system.device_message set state = 'sent', sent_at = :now, lease_until = null, updated = :now"
                        + " where id = :id and state = 'queued'")
                .bind("now", utc(now))
                .bind("id", id)
                .fetch().rowsUpdated();
    }

    /** Broker absent: the command goes later (retry), without a lease. */
    public Mono<Long> retryLater(String id, Instant next, Instant now) {
        return this.db.sql("update s_system.device_message set lease_until = null, available_at = :next, updated = :now"
                        + " where id = :id and state = 'queued'")
                .bind("next", utc(next))
                .bind("now", utc(now))
                .bind("id", id)
                .fetch().rowsUpdated();
    }

    /** A command that cannot be published (desired without a device): closed, with its reason. */
    public Mono<Long> abandon(String id, String reason, Instant now) {
        return this.db.sql("update s_system.device_message set state = 'expired', reason = :reason, lease_until = null, updated = :now"
                        + " where id = :id and state = 'queued'")
                .bind("reason", reason)
                .bind("now", utc(now))
                .bind("id", id)
                .fetch().rowsUpdated();
    }

    /** The {@code run} command of a run, if it has NEVER been published and is not in flight: withdrawn. */
    public Mono<Boolean> withdrawRun(String tenantId, String runId, Instant now) {
        return this.db.sql("update s_system.device_message set state = 'withdrawn', reason = 'RUN_KILLED', updated = :now"
                        + " where tenant_id = :tenant_id and run_id = :run_id and kind = 'run' and state = 'queued'"
                        + " and (lease_until is null or lease_until < :now)")
                .bind("now", utc(now))
                .bind("tenant_id", tenantId)
                .bind("run_id", runId)
                .fetch().rowsUpdated()
                .map(n -> n > 0);
    }

    /** What a device's {@code ack} acknowledged: its command, if it was still pending. */
    public record Acked(String kind, String runId, String jobId) {
    }

    public Mono<Acked> ack(String tenantId, String deviceId, String messageId, String outcome, String reason, Instant now) {
        return this.db.sql("""
                        update s_system.device_message
                           set state = :state, reason = :reason, acked_at = :now, lease_until = null, updated = :now
                         where id = :id and tenant_id = :tenant_id and device_id = :device_id and state in ('queued', 'sent')
                        returning kind, run_id, job_id
                        """)
                .bind("state", outcome)
                .bind("reason", fromOrEmpty(reason, String.class))
                .bind("now", utc(now))
                .bind("id", messageId)
                .bind("tenant_id", tenantId)
                .bind("device_id", deviceId)
                .map((row, meta) -> new Acked(row.get("kind", String.class), row.get("run_id", String.class), row.get("job_id", String.class)))
                .one();
    }

    public record Expired(String tenantId, String deviceId, String runId, String jobId) {
    }

    /**
     * The {@code run} commands left unacknowledged beyond {@code not_after} + margin: closed
     * ({@code expired}), ONCE, by a single replica; the run goes {@code failed} ({@code RUN_EXPIRED}).
     */
    public Flux<Expired> expireUnacknowledged(Instant limit, Instant now, int max) {
        return this.db.sql("""
                        update s_system.device_message m
                           set state = 'expired', reason = 'RUN_EXPIRED', lease_until = null, updated = :now
                         where m.id in (
                               select c.id from s_system.device_message c
                                where c.kind = 'run' and c.state in ('queued', 'sent') and c.not_after < :limit
                                  and (c.lease_until is null or c.lease_until < :now)
                                limit :max
                                for update of c skip locked)
                        returning m.tenant_id, m.device_id, m.run_id, m.job_id
                        """)
                .bind("now", utc(now))
                .bind("limit", utc(limit))
                .bind("max", max)
                .map((row, meta) -> new Expired(row.get("tenant_id", String.class), row.get("device_id", String.class),
                        row.get("run_id", String.class), row.get("job_id", String.class)))
                .all();
    }

    /** The delivery state of a command (tests, upcoming console). */
    public Mono<String> state(String messageId) {
        return this.db.sql("select state from s_system.device_message where id = :id")
                .bind("id", messageId)
                .map((row, meta) -> row.get("state", String.class))
                .one();
    }

    // ── desired state ─────────────────────────────────────────────────────────────────────────────

    /**
     * Adds (or replaces) a wanted service, ADVANCES the device's generation and stores a
     * {@code desired} command: a single statement, hence atomic — two concurrent changes give
     * two distinct generations.
     */
    public Mono<Long> addService(String tenantId, String deviceId, String runId, String jobId, String spec, String messageId,
                                 Instant availableAt, Instant now) {
        return this.db.sql("""
                        with s as (
                            insert into s_system.device_service (run_id, tenant_id, device_id, spec, created)
                            values (:run_id, :tenant_id, :device_id, :spec, :now)
                            on conflict (run_id) do update set spec = excluded.spec
                            returning run_id),
                        g as (
                            update s_system.device set desired_generation = desired_generation + 1
                             where tenant_id = :tenant_id and id = :device_id
                            returning desired_generation)
                        insert into s_system.device_message
                            (id, tenant_id, device_id, kind, run_id, job_id, state, attempts, available_at, created, updated)
                        select :id, :tenant_id, :device_id, 'desired', (select run_id from s), :job_id, 'queued', 0, :available_at, :now, :now from g
                        returning (select desired_generation from g) as generation
                        """)
                .bind("run_id", runId)
                .bind("tenant_id", tenantId)
                .bind("device_id", deviceId)
                .bind("spec", spec)
                .bind("id", messageId)
                .bind("job_id", fromOrEmpty(jobId, String.class))
                .bind("available_at", utc(availableAt))
                .bind("now", utc(now))
                .map((row, meta) -> row.get("generation", Long.class))
                .one();
    }

    /** Removes a wanted service (killed run); same atomicity. Empty if this run was not a service. */
    public Mono<Long> removeService(String tenantId, String deviceId, String runId, String messageId, Instant now) {
        return this.db.sql("""
                        with s as (
                            delete from s_system.device_service where tenant_id = :tenant_id and device_id = :device_id and run_id = :run_id
                            returning run_id),
                        g as (
                            update s_system.device set desired_generation = desired_generation + 1
                             where tenant_id = :tenant_id and id = :device_id and exists (select 1 from s)
                            returning desired_generation)
                        insert into s_system.device_message
                            (id, tenant_id, device_id, kind, run_id, state, attempts, available_at, created, updated)
                        select :id, :tenant_id, :device_id, 'desired', :run_id, 'queued', 0, :now, :now, :now from g
                        returning (select desired_generation from g) as generation
                        """)
                .bind("tenant_id", tenantId)
                .bind("device_id", deviceId)
                .bind("run_id", runId)
                .bind("id", messageId)
                .bind("now", utc(now))
                .map((row, meta) -> row.get("generation", Long.class))
                .one();
    }

    /** A {@code desired} command in response to a late {@code presence}, unless one is already pending. */
    public Mono<Long> enqueueDesiredIfNone(String tenantId, String deviceId, String messageId, Instant now) {
        return this.db.sql("""
                        insert into s_system.device_message
                            (id, tenant_id, device_id, kind, state, attempts, available_at, created, updated)
                        select :id, :tenant_id, :device_id, 'desired', 'queued', 0, :now, :now, :now
                         where not exists (select 1 from s_system.device_message
                                            where tenant_id = :tenant_id and device_id = :device_id and kind = 'desired' and state = 'queued')
                        """)
                .bind("id", messageId)
                .bind("tenant_id", tenantId)
                .bind("device_id", deviceId)
                .bind("now", utc(now))
                .fetch().rowsUpdated();
    }

    public record Service(String runId, String spec) {
    }

    public record Desired(long generation, List<Service> services) {
    }

    /** The COMPLETE desired state of a device, read in one statement (a single snapshot: generation and services). */
    public Mono<Desired> desired(String tenantId, String deviceId) {
        return this.db.sql("""
                        select d.desired_generation, s.run_id, s.spec
                          from s_system.device d
                          left join s_system.device_service s on s.tenant_id = d.tenant_id and s.device_id = d.id
                         where d.tenant_id = :tenant_id and d.id = :device_id
                         order by s.created, s.run_id
                        """)
                .bind("tenant_id", tenantId)
                .bind("device_id", deviceId)
                .map((row, meta) -> new Object[]{row.get("desired_generation", Long.class), row.get("run_id", String.class), row.get("spec", String.class)})
                .all()
                .collectList()
                .flatMap(rows -> {
                    if (rows.isEmpty()) {
                        return Mono.empty();
                    }
                    long generation = rows.getFirst()[0] == null ? 0L : (Long) rows.getFirst()[0];
                    List<Service> services = new ArrayList<>();
                    for (Object[] r : rows) {
                        if (r[1] != null) {
                            services.add(new Service((String) r[1], (String) r[2]));
                        }
                    }
                    return Mono.just(new Desired(generation, services));
                });
    }

    public Mono<Boolean> isService(String tenantId, String runId) {
        return this.db.sql("select 1 as one from s_system.device_service where tenant_id = :tenant_id and run_id = :run_id")
                .bind("tenant_id", tenantId)
                .bind("run_id", runId)
                .map((row, meta) -> Boolean.TRUE)
                .first()
                .defaultIfEmpty(Boolean.FALSE);
    }

    // ── received events ────────────────────────────────────────────────────────────────────────

    /** Idempotence (§4): {@code true} if THIS event is seen for the first time (key (device, id)). */
    public Mono<Boolean> claimEvent(String tenantId, String deviceId, String eventId, String kind, Instant now) {
        return this.db.sql("insert into s_system.device_event (device_id, id, tenant_id, kind, received_at)"
                        + " values (:device_id, :id, :tenant_id, :kind, :now) on conflict do nothing")
                .bind("device_id", deviceId)
                .bind("id", eventId)
                .bind("tenant_id", tenantId)
                .bind("kind", kind)
                .bind("now", utc(now))
                .fetch().rowsUpdated()
                .map(n -> n > 0);
    }

    /** The processing failed (database unavailable): the event becomes "never seen" again, the broker redelivers it. */
    public Mono<Void> forgetEvent(String deviceId, String eventId) {
        return this.db.sql("delete from s_system.device_event where device_id = :device_id and id = :id")
                .bind("device_id", deviceId)
                .bind("id", eventId)
                .then();
    }

    /** {@code presence}: online / offline, seen now, agent version; returns the wanted generation. */
    public Mono<Long> presence(String tenantId, String deviceId, boolean online, String agentVersion, Instant now) {
        return this.db.sql("""
                        update s_system.device
                           set online = :online, last_seen = :now, agent_version = coalesce(:agent_version, agent_version)
                         where tenant_id = :tenant_id and id = :device_id
                        returning desired_generation
                        """)
                .bind("online", online)
                .bind("now", utc(now))
                .bind("agent_version", fromOrEmpty(agentVersion, String.class))
                .bind("tenant_id", tenantId)
                .bind("device_id", deviceId)
                .map((row, meta) -> row.get("desired_generation", Long.class))
                .one();
    }

    /**
     * The run designated by an event, with its job, its project and its device; {@code endedAt}: when it
     * became terminal ({@code finished_at}, failing that its last write), {@code null} if it is not.
     */
    public record RunRef(String runId, String jobId, String projectId, String deviceId, String status, Instant endedAt) {
        public RunRef(String runId, String jobId, String projectId, String deviceId, String status) {
            this(runId, jobId, projectId, deviceId, status, null);
        }
    }

    public Mono<RunRef> run(String tenantId, String runId) {
        return this.db.sql("""
                        select r.id, r.job_id, j.project_id, r.device_id, r.status, coalesce(r.finished_at, r.updated) as ended_at
                          from s_system.run r join s_system.job j on j.id = r.job_id
                         where r.tenant_id = :tenant_id and r.id = :run_id
                        """)
                .bind("tenant_id", tenantId)
                .bind("run_id", runId)
                .map((row, meta) -> {
                    String status = row.get("status", String.class);
                    return new RunRef(row.get("id", String.class), row.get("job_id", String.class),
                            row.get("project_id", String.class), row.get("device_id", String.class), status,
                            graal.systems.system.RunStatuses.isTerminal(status) ? instant(row, "ended_at") : null);
                })
                .one();
    }

    /** What the revocation of a device withdrew, and its runs left open (to be failed). */
    public record Revoked(long messages, long services, List<RunRef> openRuns) {
    }

    /**
     * Debt 61: a deleted device receives nothing anymore. Its pending commands (never published nor in flight)
     * are withdrawn ({@code DEVICE_REVOKED}), its desired state emptied; its unfinished runs are returned so that
     * the caller fails them through {@link EdgeRunEvents} (same effects as any failure: notifications,
     * triggers, usage). Its OPEN connection is closed separately ({@link EdgeBrokerConnections}): the MQTT
     * plugin does not ask the hook again for a topic permission already granted (measured on dev on 2026-10-23).
     */
    public Mono<Revoked> revokeDevice(String tenantId, String deviceId, Instant now) {
        Mono<Long> messages = this.db.sql("update s_system.device_message set state = 'withdrawn', reason = 'DEVICE_REVOKED', updated = :now"
                        + " where tenant_id = :tenant_id and device_id = :device_id and state = 'queued'"
                        + " and (lease_until is null or lease_until < :now)")
                .bind("now", utc(now))
                .bind("tenant_id", tenantId)
                .bind("device_id", deviceId)
                .fetch().rowsUpdated();
        Mono<Long> services = this.db.sql("delete from s_system.device_service where tenant_id = :tenant_id and device_id = :device_id")
                .bind("tenant_id", tenantId)
                .bind("device_id", deviceId)
                .fetch().rowsUpdated();
        Mono<List<RunRef>> runs = this.db.sql("""
                        select r.id, r.job_id, j.project_id, r.device_id, r.status
                          from s_system.run r join s_system.job j on j.id = r.job_id
                         where r.tenant_id = :tenant_id and r.device_id = :device_id and r.finished_at is null
                        """)
                .bind("tenant_id", tenantId)
                .bind("device_id", deviceId)
                .map((row, meta) -> new RunRef(row.get("id", String.class), row.get("job_id", String.class),
                        row.get("project_id", String.class), row.get("device_id", String.class), row.get("status", String.class)))
                .all()
                .filter(r -> !graal.systems.system.RunStatuses.isTerminal(r.status()))
                .collectList();
        return messages.flatMap(m -> services.flatMap(s -> runs.map(r -> new Revoked(m, s, r))));
    }

    /** The tenant of a device (the broker only gives the device's id, §5). */
    public Mono<String> deviceTenant(String deviceId) {
        return this.db.sql("select tenant_id from s_system.device where id = :id")
                .bind("id", deviceId)
                .map((row, meta) -> row.get("tenant_id", String.class))
                .first();
    }

    // ── tokens broker ───────────────────────────────────────────────────────────────────────────

    /**
     * The nonce of a broker token (§5): {@code true} on its first presentation, and on the following ones as long
     * as they stay within the window ({@code firstSeen ≥ windowStart}) and under {@code maxUses} — a single
     * statement, hence correct with two replicas. {@code false} afterwards: a replayed token.
     */
    public Mono<Boolean> claimBrokerNonce(String deviceId, String nonce, Instant now, Instant windowStart, int maxUses, Instant expiresAt) {
        return this.db.sql("""
                        insert into s_system.edge_broker_nonce (device_id, nonce, first_seen, uses, expires_at)
                        values (:device_id, :nonce, :now, 1, :expires_at)
                        on conflict (device_id, nonce) do update set uses = edge_broker_nonce.uses + 1
                         where edge_broker_nonce.first_seen >= :window_start and edge_broker_nonce.uses < :max_uses
                        returning uses
                        """)
                .bind("device_id", deviceId)
                .bind("nonce", nonce)
                .bind("now", utc(now))
                .bind("expires_at", utc(expiresAt))
                .bind("window_start", utc(windowStart))
                .bind("max_uses", maxUses)
                .map((row, meta) -> Boolean.TRUE)
                .all()
                .hasElements();
    }

    // ── sent logs ────────────────────────────────────────────────────────────────────────

    public record LogLine(Instant at, String stream, String line) {
    }

    public record StoredLine(long id, Instant at, String stream, String line) {
    }

    /** What a run has already kept: lines and BYTES (UTF-8 of the line text), for the ceilings. */
    public record LogUsage(long lines, long bytes) {
    }

    public Mono<LogUsage> logUsage(String tenantId, String runId) {
        return this.db.sql("select count(*) as n, coalesce(sum(octet_length(line)), 0) as b"
                        + " from s_system.device_run_log where tenant_id = :tenant_id and run_id = :run_id")
                .bind("tenant_id", tenantId)
                .bind("run_id", runId)
                .map((row, meta) -> new LogUsage(number(row.get("n")), number(row.get("b"))))
                .one()
                .defaultIfEmpty(new LogUsage(0, 0));
    }

    private static long number(Object value) {
        return value instanceof Number n ? n.longValue() : 0L;
    }

    /** Lines already kept for a run (ceiling). */
    public Mono<Long> logCount(String tenantId, String runId) {
        return logUsage(tenantId, runId).map(LogUsage::lines);
    }

    /** Rows per statement: 5 parameters per row, far from the PostgreSQL protocol bound of 65,535. */
    static final int LOG_ROWS_PER_INSERT = 500;

    /**
     * Adds a batch BY BATCHES of statements (one per {@value #LOG_ROWS_PER_INSERT} lines, not one per
     * line); a {@code (run, seq, idx)} already seen is ignored. Returns the number of lines written.
     */
    public Mono<Long> appendLogs(String tenantId, String deviceId, String runId, long seq, List<LogLine> lines) {
        return appendLogs(tenantId, deviceId, runId, seq, lines, java.time.Instant.now());
    }

    public Mono<Long> appendLogs(String tenantId, String deviceId, String runId, long seq, List<LogLine> lines, Instant receivedAt) {
        if (lines.isEmpty()) {
            return Mono.just(0L);
        }
        return Flux.range(0, (lines.size() + LOG_ROWS_PER_INSERT - 1) / LOG_ROWS_PER_INSERT)
                .concatMap(chunk -> {
                    int from = chunk * LOG_ROWS_PER_INSERT;
                    int to = Math.min(lines.size(), from + LOG_ROWS_PER_INSERT);
                    StringBuilder sql = new StringBuilder("insert into s_system.device_run_log"
                            + " (tenant_id, device_id, run_id, seq, idx, at, stream, line, received_at) values ");
                    for (int i = from; i < to; i++) {
                        if (i > from) {
                            sql.append(", ");
                        }
                        // idx is an integer computed here, never an input: as a literal.
                        sql.append("(:tenant_id, :device_id, :run_id, :seq, ").append(i)
                                .append(", :at").append(i).append(", :stream").append(i).append(", :line").append(i).append(", :received_at)");
                    }
                    sql.append(" on conflict (run_id, seq, idx) do nothing");
                    DatabaseClient.GenericExecuteSpec spec = this.db.sql(sql.toString())
                            .bind("tenant_id", tenantId)
                            .bind("device_id", deviceId)
                            .bind("run_id", runId)
                            .bind("seq", seq)
                            .bind("received_at", utc(receivedAt));
                    for (int i = from; i < to; i++) {
                        spec = spec.bind("at" + i, utc(lines.get(i).at()))
                                .bind("stream" + i, fromOrEmpty(lines.get(i).stream(), String.class))
                                .bind("line" + i, lines.get(i).line());
                    }
                    return spec.fetch().rowsUpdated();
                })
                .reduce(0L, Long::sum);
    }

    /** A page of log, in order of arrival, after the cursor {@code afterId}. */
    public Flux<StoredLine> logs(String tenantId, String runId, long afterId, int limit) {
        return this.db.sql("""
                        select id, at, stream, line from s_system.device_run_log
                         where tenant_id = :tenant_id and run_id = :run_id and id > :after
                         order by id limit :limit
                        """)
                .bind("tenant_id", tenantId)
                .bind("run_id", runId)
                .bind("after", afterId)
                .bind("limit", limit)
                .map((row, meta) -> new StoredLine(row.get("id", Long.class), instant(row, "at"), row.get("stream", String.class), row.get("line", String.class)))
                .all();
    }

    // ── enrollment codes ──────────────────────────────────────────────────────────────────────

    public record Code(String tenantId, String enrollmentId, Instant expiresAt) {
    }

    public Mono<Void> saveCode(String digest, String tenantId, String enrollmentId, Instant expiresAt, Instant now) {
        return this.db.sql("insert into s_system.enrollment_code (digest, tenant_id, enrollment_id, expires_at, created)"
                        + " values (:digest, :tenant_id, :enrollment_id, :expires_at, :now)")
                .bind("digest", digest)
                .bind("tenant_id", tenantId)
                .bind("enrollment_id", enrollmentId)
                .bind("expires_at", utc(expiresAt))
                .bind("now", utc(now))
                .then();
    }

    public Mono<Code> findCode(String digest) {
        return this.db.sql("select tenant_id, enrollment_id, expires_at from s_system.enrollment_code where digest = :digest")
                .bind("digest", digest)
                .map((row, meta) -> new Code(row.get("tenant_id", String.class), row.get("enrollment_id", String.class), instant(row, "expires_at")))
                .one();
    }

    /** Single use: {@code DELETE … RETURNING} — of two simultaneous enrollments of the same code, only one wins. */
    public Mono<Boolean> consumeCode(String digest, Instant now) {
        return this.db.sql("delete from s_system.enrollment_code where digest = :digest and expires_at > :now returning digest")
                .bind("digest", digest)
                .bind("now", utc(now))
                .map((row, meta) -> Boolean.TRUE)
                .all()
                .hasElements();
    }

    // ── cleanup ──────────────────────────────────────────────────────────────────────────────────

    public Mono<Long> purge(Instant eventsBefore, Instant messagesBefore, Instant now) {
        return purge(eventsBefore, messagesBefore, messagesBefore, now);
    }

    /**
     * The cleanup (retention {@code graal.edge.retention}): received events (idempotence), expired codes,
     * closed commands, sent logs (by their time of RECEIPT, not the device's).
     */
    public Mono<Long> purge(Instant eventsBefore, Instant messagesBefore, Instant logsBefore, Instant now) {
        return this.db.sql("delete from s_system.device_event where received_at < :before").bind("before", utc(eventsBefore)).fetch().rowsUpdated()
                .flatMap(a -> this.db.sql("delete from s_system.enrollment_code where expires_at < :now").bind("now", utc(now)).fetch().rowsUpdated().map(b -> a + b))
                .flatMap(a -> this.db.sql("delete from s_system.device_message where state not in ('queued') and updated < :before")
                        .bind("before", utc(messagesBefore)).fetch().rowsUpdated().map(b -> a + b))
                .flatMap(a -> this.db.sql("delete from s_system.device_run_log where received_at < :before")
                        .bind("before", utc(logsBefore)).fetch().rowsUpdated().map(b -> a + b))
                .flatMap(a -> this.db.sql("delete from s_system.edge_broker_nonce where expires_at < :now")
                        .bind("now", utc(now.minusSeconds(300))).fetch().rowsUpdated().map(b -> a + b));
    }

    static Optional<String> nonBlank(String s) {
        return s == null || s.isBlank() ? Optional.empty() : Optional.of(s);
    }
}
