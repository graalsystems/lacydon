// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.storage.job.jdbc;

import graal.systems.system.NotificationDelivery;
import graal.systems.system.adapter.NotificationDeliveryRepositoryAdapter;
import io.r2dbc.spi.Row;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Collection;

import static org.springframework.r2dbc.core.Parameter.fromOrEmpty;

/** Voir {@link NotificationDeliveryRepositoryAdapter} ; tables du changelog {@code job-updates-1.20}. */
@Service
public class R2dbcNotificationDeliveryRepositoryAdapterImpl implements NotificationDeliveryRepositoryAdapter {

    private final DatabaseClient databaseClient;

    @Autowired
    public R2dbcNotificationDeliveryRepositoryAdapterImpl(DatabaseClient databaseClient) {
        this.databaseClient = databaseClient;
    }

    private static OffsetDateTime utc(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }

    static NotificationDelivery delivery(Row row) {
        NotificationDelivery d = new NotificationDelivery();
        d.setId(row.get("id", String.class));
        d.setSourceKind(row.get("source_kind", String.class));
        d.setSourceId(row.get("source_id", String.class));
        d.setRunId(row.get("run_id", String.class));
        d.setNotificationId(row.get("notification_id", String.class));
        d.setType(row.get("type", String.class));
        d.setEvent(row.get("event", String.class));
        d.setOutcome(row.get("outcome", String.class));
        d.setAttempts(row.get("attempts", Integer.class));
        d.setStatusCode(row.get("status_code", Integer.class));
        d.setError(row.get("error", String.class));
        d.setDestination(row.get("destination", String.class));
        d.setDurationMs(row.get("duration_ms", Long.class));
        OffsetDateTime created = row.get("created", OffsetDateTime.class);
        d.setCreated(created == null ? null : created.toInstant());
        return d;
    }

    @Override
    public Mono<Void> record(String tenantId, NotificationDelivery d, Instant before, int keep) {
        Mono<Void> insert = this.databaseClient.sql("insert into s_system.notification_delivery (id, tenant_id, source_kind, source_id,"
                        + " run_id, notification_id, type, event, outcome, attempts, status_code, error, destination, duration_ms, created)"
                        + " values (:id, :tenant_id, :source_kind, :source_id, :run_id, :notification_id, :type, :event, :outcome,"
                        + " :attempts, :status_code, :error, :destination, :duration_ms, :created)")
                .bind("id", d.getId())
                .bind("tenant_id", tenantId)
                .bind("source_kind", d.getSourceKind())
                .bind("source_id", d.getSourceId())
                .bind("run_id", fromOrEmpty(d.getRunId(), String.class))
                .bind("notification_id", fromOrEmpty(d.getNotificationId(), String.class))
                .bind("type", d.getType())
                .bind("event", d.getEvent())
                .bind("outcome", d.getOutcome())
                .bind("attempts", d.getAttempts() == null ? 1 : d.getAttempts())
                .bind("status_code", fromOrEmpty(d.getStatusCode(), Integer.class))
                .bind("error", fromOrEmpty(d.getError(), String.class))
                .bind("destination", fromOrEmpty(d.getDestination(), String.class))
                .bind("duration_ms", fromOrEmpty(d.getDurationMs(), Long.class))
                .bind("created", utc(d.getCreated()))
                .then();
        // La rétention se tient à l'écriture, sans balayage à part : tout envoi trop ancien (toutes sources,
        // celles des jobs supprimés comprises), et ce qui dépasse le plafond de la source écrite.
        Mono<Void> prune = this.databaseClient.sql("delete from s_system.notification_delivery where created < :before"
                        + " or (tenant_id = :tenant_id and source_kind = :source_kind and source_id = :source_id and id not in ("
                        + "select id from s_system.notification_delivery where tenant_id = :tenant_id and source_kind = :source_kind"
                        + " and source_id = :source_id order by created desc, id desc limit :keep))")
                .bind("tenant_id", tenantId)
                .bind("source_kind", d.getSourceKind())
                .bind("source_id", d.getSourceId())
                .bind("before", utc(before))
                .bind("keep", keep)
                .then();
        return insert.then(prune);
    }

    @Override
    public Flux<NotificationDelivery> findBySource(String tenantId, String sourceKind, String sourceId, int limit) {
        return this.databaseClient.sql("select * from s_system.notification_delivery where tenant_id = :tenant_id"
                        + " and source_kind = :source_kind and source_id = :source_id order by created desc, id desc limit :limit")
                .bind("tenant_id", tenantId)
                .bind("source_kind", sourceKind)
                .bind("source_id", sourceId)
                .bind("limit", limit)
                .map((row, meta) -> delivery(row))
                .all();
    }

    @Override
    public Mono<Void> saveSecret(String tenantId, String sourceKind, String sourceId, String notificationId, String sealed, Instant created) {
        return this.databaseClient.sql("insert into s_system.notification_secret (id, tenant_id, source_kind, source_id, secret, created)"
                        + " values (:id, :tenant_id, :source_kind, :source_id, :secret, :created)")
                .bind("id", notificationId)
                .bind("tenant_id", tenantId)
                .bind("source_kind", sourceKind)
                .bind("source_id", sourceId)
                .bind("secret", sealed)
                .bind("created", utc(created))
                .then();
    }

    @Override
    public Mono<String> sealedSecret(String tenantId, String notificationId) {
        return this.databaseClient.sql("select secret from s_system.notification_secret where tenant_id = :tenant_id and id = :id")
                .bind("tenant_id", tenantId)
                .bind("id", notificationId)
                .map((row, meta) -> row.get("secret", String.class))
                .one();
    }

    @Override
    public Mono<Void> forgetSecretsExcept(String tenantId, String sourceKind, String sourceId, Collection<String> kept) {
        // `<> all(:kept)` sur un tableau vide est vrai : tout part, c'est voulu (plus aucun webhook).
        return this.databaseClient.sql("delete from s_system.notification_secret where tenant_id = :tenant_id"
                        + " and source_kind = :source_kind and source_id = :source_id and id <> all(:kept)")
                .bind("tenant_id", tenantId)
                .bind("source_kind", sourceKind)
                .bind("source_id", sourceId)
                .bind("kept", kept.toArray(String[]::new))
                .then();
    }

    @Override
    public Flux<String> secretIds(String tenantId, String sourceKind, String sourceId) {
        return this.databaseClient.sql("select id from s_system.notification_secret where tenant_id = :tenant_id"
                        + " and source_kind = :source_kind and source_id = :source_id")
                .bind("tenant_id", tenantId)
                .bind("source_kind", sourceKind)
                .bind("source_id", sourceId)
                .map((row, meta) -> row.get("id", String.class))
                .all();
    }
}
