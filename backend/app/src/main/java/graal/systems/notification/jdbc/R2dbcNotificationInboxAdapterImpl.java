package graal.systems.notification.jdbc;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.notification.Notification;
import graal.systems.notification.adapter.NotificationInboxAdapter;
import io.r2dbc.spi.Readable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;

/**
 * {@link NotificationInboxAdapter} on {@code s_notification.notification} (audit R3.6).
 *
 * <p>The purge follows the write, in the same chain: beyond {@code keep} rows for a
 * recipient, the oldest go. The table therefore stays bounded to {@code keep} rows per
 * recipient, with no background task — what the in-memory list did, but shared.</p>
 */
@Service
public class R2dbcNotificationInboxAdapterImpl implements NotificationInboxAdapter {

    private final DatabaseClient databaseClient;
    private final ObjectMapper objectMapper;

    @Autowired
    public R2dbcNotificationInboxAdapterImpl(DatabaseClient databaseClient, ObjectMapper objectMapper) {
        this.databaseClient = databaseClient;
        this.objectMapper = objectMapper;
    }

    @Override
    public Mono<Long> append(String tenantId, Notification notification, int keep) {
        // In-memory serialization, nothing blocking: Mono.defer, not fromCallable.
        return Mono.defer(() -> Mono.just(this.objectMapper.writeValueAsString(notification)))
                .flatMap(payload -> withLink(this.databaseClient.sql("""
                                insert into s_notification.notification (tenant_id, recipient, payload, created, link)
                                values (:tenant_id, :recipient, :payload, :created, :link)
                                returning seq
                                """), notification.getLink())
                        .bind("tenant_id", tenantId)
                        .bind("recipient", notification.getTo())
                        .bind("payload", payload)
                        // `timestamp` columns without time zone: we write UTC (see GraalApplication#main)
                        .bind("created", LocalDateTime.ofInstant(Instant.now(), ZoneOffset.UTC))
                        .map((row, meta) -> row.get("seq", Long.class))
                        .one())
                .flatMap(seq -> this.databaseClient.sql("""
                                delete from s_notification.notification
                                where recipient = :recipient
                                  and seq <= (select seq from s_notification.notification
                                              where recipient = :recipient
                                              order by seq desc offset :keep limit 1)
                                """)
                        .bind("recipient", notification.getTo())
                        .bind("keep", keep)
                        .fetch()
                        .rowsUpdated()
                        .thenReturn(seq));
    }

    private static DatabaseClient.GenericExecuteSpec withLink(DatabaseClient.GenericExecuteSpec spec, String link) {
        return link == null ? spec.bindNull("link", String.class) : spec.bind("link", link);
    }

    @Override
    public Flux<Notification> latest(String recipient, int limit) {
        return this.databaseClient.sql("""
                        select seq, tenant_id, payload, created, link from (
                            select seq, tenant_id, payload, created, link from s_notification.notification
                            where recipient = :recipient
                            order by seq desc limit :limit
                        ) recentes order by seq asc
                        """)
                .bind("recipient", recipient)
                .bind("limit", limit)
                .map((row, meta) -> read(row))
                .all();
    }

    @Override
    public Mono<Notification> find(long seq) {
        return this.databaseClient.sql("select seq, tenant_id, payload, created, link from s_notification.notification where seq = :seq")
                .bind("seq", seq)
                .map((row, meta) -> read(row))
                .one();
    }

    /** The document as sent, plus what the table holds: number, organization, time of writing and link. */
    private Notification read(Readable row) {
        Notification notification = this.objectMapper.readValue(row.get("payload", String.class), Notification.class);
        notification.setId(row.get("seq", Long.class));
        notification.setTenantId(row.get("tenant_id", String.class));
        notification.setCreated(row.get("created", LocalDateTime.class).toInstant(ZoneOffset.UTC));
        notification.setLink(row.get("link", String.class));
        return notification;
    }
}
