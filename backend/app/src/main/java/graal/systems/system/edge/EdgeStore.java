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
 * Les tables {@code s_system} de l'edge (changelog {@code job-updates-1.20-edge}) : boîte d'envoi,
 * idempotence des événements, journaux envoyés, services voulus, codes d'enrôlement, présence.
 *
 * <p>Chaque écriture qui doit être UNIQUE à deux répliques l'est par la base, en UNE instruction :
 * {@code FOR UPDATE SKIP LOCKED} + bail pour la publication, clé primaire pour l'idempotence,
 * {@code DELETE … RETURNING} pour le code à usage unique, une CTE pour la génération de l'état désiré.</p>
 */
public class EdgeStore {

    public static final String QUEUED = "queued";
    public static final String SENT = "sent";
    public static final String EXPIRED = "expired";
    /** Une commande {@code run} retirée avant sa publication (le run a été tué) : jamais envoyée. */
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

    // ── boîte d'envoi ───────────────────────────────────────────────────────────────────────────

    /** Une ligne de {@code s_system.device_message} telle que l'éditeur la publie. */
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

    /** Le run est écrit : ses commandes retenues partent tout de suite. */
    public Mono<Long> release(String tenantId, String runId, Instant now) {
        return this.db.sql("update s_system.device_message set available_at = :now, updated = :now"
                        + " where tenant_id = :tenant_id and run_id = :run_id and state = 'queued' and available_at > :now")
                .bind("now", utc(now))
                .bind("tenant_id", tenantId)
                .bind("run_id", runId)
                .fetch().rowsUpdated();
    }

    /**
     * Prend au plus {@code limit} commandes à publier, pour {@code lease} : UNE seule réplique les voit
     * ({@code FOR UPDATE SKIP LOCKED}, puis le bail). Une commande d'un device dont une autre commande
     * est en vol chez une autre réplique attend (l'ordre d'un device est conservé, §2). Une commande
     * {@code run} échue n'est plus publiée : {@link #expireUnacknowledged} la clôt.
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
                                  -- Dette 61 : rien ne part vers un device supprimé (commande remise en file après sa révocation).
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

    /** Broker absent : la commande repart plus tard (reprise), sans bail. */
    public Mono<Long> retryLater(String id, Instant next, Instant now) {
        return this.db.sql("update s_system.device_message set lease_until = null, available_at = :next, updated = :now"
                        + " where id = :id and state = 'queued'")
                .bind("next", utc(next))
                .bind("now", utc(now))
                .bind("id", id)
                .fetch().rowsUpdated();
    }

    /** Une commande qu'on ne peut pas publier (désirée sans device) : close, avec sa raison. */
    public Mono<Long> abandon(String id, String reason, Instant now) {
        return this.db.sql("update s_system.device_message set state = 'expired', reason = :reason, lease_until = null, updated = :now"
                        + " where id = :id and state = 'queued'")
                .bind("reason", reason)
                .bind("now", utc(now))
                .bind("id", id)
                .fetch().rowsUpdated();
    }

    /** La commande {@code run} d'un run, si elle n'a JAMAIS été publiée ni n'est en vol : retirée. */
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

    /** Ce que l'{@code ack} d'un device a acquitté : sa commande, si elle était encore en attente. */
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
     * Les commandes {@code run} restées sans acquittement au-delà de {@code not_after} + marge : closes
     * ({@code expired}), UNE fois, par une seule réplique ; le run passe {@code failed} ({@code RUN_EXPIRED}).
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

    /** L'état de livraison d'une commande (tests, console à venir). */
    public Mono<String> state(String messageId) {
        return this.db.sql("select state from s_system.device_message where id = :id")
                .bind("id", messageId)
                .map((row, meta) -> row.get("state", String.class))
                .one();
    }

    // ── état désiré ─────────────────────────────────────────────────────────────────────────────

    /**
     * Ajoute (ou remplace) un service voulu, AVANCE la génération du device et range une commande
     * {@code desired} : une seule instruction, donc atomique — deux changements concurrents donnent
     * deux générations distinctes.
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

    /** Retire un service voulu (run tué) ; même atomicité. Vide si ce run n'était pas un service. */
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

    /** Une commande {@code desired} en réponse à une {@code presence} en retard, sauf s'il y en a déjà une en attente. */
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

    /** L'état désiré COMPLET d'un device, lu en une instruction (un seul instantané : génération et services). */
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

    // ── événements reçus ────────────────────────────────────────────────────────────────────────

    /** Idempotence (§4) : {@code true} si CET événement est vu pour la première fois (clé (device, id)). */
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

    /** Le traitement a échoué (base indisponible) : l'événement redevient « jamais vu », le broker le redonne. */
    public Mono<Void> forgetEvent(String deviceId, String eventId) {
        return this.db.sql("delete from s_system.device_event where device_id = :device_id and id = :id")
                .bind("device_id", deviceId)
                .bind("id", eventId)
                .then();
    }

    /** {@code presence} : en ligne / hors ligne, vu maintenant, version de l'agent ; rend la génération voulue. */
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
     * Le run désigné par un événement, avec son job, son projet et son device ; {@code endedAt} : quand il
     * est devenu terminal ({@code finished_at}, à défaut sa dernière écriture), {@code null} s'il ne l'est pas.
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

    /** Ce que la révocation d'un device a retiré, et ses runs restés ouverts (à faire échouer). */
    public record Revoked(long messages, long services, List<RunRef> openRuns) {
    }

    /**
     * Dette 61 : un device supprimé ne reçoit plus rien. Ses commandes en attente (jamais publiées ni en vol)
     * sont retirées ({@code DEVICE_REVOKED}), son état désiré vidé ; ses runs non terminés sont rendus pour que
     * l'appelant les fasse échouer par {@link EdgeRunEvents} (mêmes effets que tout échec : notifications,
     * déclencheurs, usage). Sa connexion OUVERTE est fermée à part ({@link EdgeBrokerConnections}) : le plugin
     * MQTT ne redemande pas au hook un droit de sujet déjà accordé (mesuré sur dev le 2026-10-23).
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

    /** Le locataire d'un device (le broker ne donne que l'identifiant du device, §5). */
    public Mono<String> deviceTenant(String deviceId) {
        return this.db.sql("select tenant_id from s_system.device where id = :id")
                .bind("id", deviceId)
                .map((row, meta) -> row.get("tenant_id", String.class))
                .first();
    }

    // ── jetons broker ───────────────────────────────────────────────────────────────────────────

    /**
     * Le nonce d'un jeton broker (§5) : {@code true} à sa première présentation, et aux suivantes tant
     * qu'elles restent dans la fenêtre ({@code firstSeen ≥ windowStart}) et sous {@code maxUses} — une seule
     * instruction, donc juste à deux répliques. {@code false} ensuite : un jeton rejoué.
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

    // ── journaux envoyés ────────────────────────────────────────────────────────────────────────

    public record LogLine(Instant at, String stream, String line) {
    }

    public record StoredLine(long id, Instant at, String stream, String line) {
    }

    /** Ce qu'un run a déjà gardé : lignes et OCTETS (UTF-8 du texte des lignes), pour les plafonds. */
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

    /** Lignes déjà gardées pour un run (plafond). */
    public Mono<Long> logCount(String tenantId, String runId) {
        return logUsage(tenantId, runId).map(LogUsage::lines);
    }

    /** Lignes par instruction : 5 paramètres par ligne, loin de la borne de 65 535 du protocole PostgreSQL. */
    static final int LOG_ROWS_PER_INSERT = 500;

    /**
     * Ajoute un lot PAR LOTS d'instructions (une par {@value #LOG_ROWS_PER_INSERT} lignes, pas une par
     * ligne) ; un {@code (run, seq, idx)} déjà vu est ignoré. Rend le nombre de lignes écrites.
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
                        // idx est un entier calculé ici, jamais une entrée : en littéral.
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

    /** Une page de journal, dans l'ordre d'arrivée, après le curseur {@code afterId}. */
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

    // ── codes d'enrôlement ──────────────────────────────────────────────────────────────────────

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

    /** Usage unique : {@code DELETE … RETURNING} — de deux enrôlements simultanés du même code, un seul gagne. */
    public Mono<Boolean> consumeCode(String digest, Instant now) {
        return this.db.sql("delete from s_system.enrollment_code where digest = :digest and expires_at > :now returning digest")
                .bind("digest", digest)
                .bind("now", utc(now))
                .map((row, meta) -> Boolean.TRUE)
                .all()
                .hasElements();
    }

    // ── ménage ──────────────────────────────────────────────────────────────────────────────────

    public Mono<Long> purge(Instant eventsBefore, Instant messagesBefore, Instant now) {
        return purge(eventsBefore, messagesBefore, messagesBefore, now);
    }

    /**
     * Le ménage (rétention {@code graal.edge.retention}) : événements reçus (idempotence), codes échus,
     * commandes closes, journaux envoyés (à leur heure de RÉCEPTION, pas celle du device).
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
