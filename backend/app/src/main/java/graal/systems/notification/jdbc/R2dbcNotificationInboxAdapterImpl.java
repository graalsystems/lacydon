package graal.systems.notification.jdbc;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.notification.Notification;
import graal.systems.notification.Sender;
import graal.systems.notification.adapter.NotificationInboxAdapter;
import io.r2dbc.spi.Readable;
import org.apache.commons.lang3.StringUtils;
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
 * <p>The purge follows the write, in the same chain: beyond {@code keep} rows of the platform, {@code keep} of the
 * senders and {@code perSender} of one of them, the oldest go. The table therefore stays bounded per recipient, with no
 * background task — what the in-memory list did, but shared.</p>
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
    public Mono<Long> append(String tenantId, Notification notification, int keep, int perSender) {
        // In-memory serialization, nothing blocking: Mono.defer, not fromCallable.
        return Mono.defer(() -> Mono.just(this.objectMapper.writeValueAsString(notification)))
                .flatMap(payload -> optional(this.databaseClient.sql("""
                                insert into s_notification.notification (tenant_id, recipient, payload, created, link, sender, sender_name)
                                values (:tenant_id, :recipient, :payload, :created, :link, :sender, :sender_name)
                                returning seq
                                """), notification)
                        .bind("tenant_id", tenantId)
                        .bind("recipient", notification.getTo())
                        .bind("payload", payload)
                        // `timestamp` columns without time zone: we write UTC (see GraalApplication#main)
                        .bind("created", LocalDateTime.ofInstant(Instant.now(), ZoneOffset.UTC))
                        .map((row, meta) -> row.get("seq", Long.class))
                        .one())
                .flatMap(seq -> this.databaseClient.sql("""
                                delete from s_notification.notification
                                where seq in (select seq from (
                                    select seq, sender,
                                           row_number() over (partition by sender order by seq desc) as of_sender,
                                           row_number() over (partition by sender is null order by seq desc) as of_kind
                                    from s_notification.notification
                                    where recipient = :recipient) kept
                                  where of_kind > :keep or (sender is not null and of_sender > :per_sender))
                                """)
                        .bind("recipient", notification.getTo())
                        .bind("keep", keep)
                        .bind("per_sender", perSender)
                        .fetch()
                        .rowsUpdated()
                        .thenReturn(seq));
    }

    private static DatabaseClient.GenericExecuteSpec optional(DatabaseClient.GenericExecuteSpec spec, Notification notification) {
        Sender sender = notification.getSender();
        return bind(bind(bind(spec, "link", notification.getLink()),
                "sender", sender == null ? null : sender.type() + ":" + sender.id()),
                "sender_name", sender == null ? null : StringUtils.truncate(sender.name(), 255));
    }

    private static DatabaseClient.GenericExecuteSpec bind(DatabaseClient.GenericExecuteSpec spec, String name, String value) {
        return value == null ? spec.bindNull(name, String.class) : spec.bind(name, value);
    }

    @Override
    public Flux<Notification> latest(String recipient, int limit) {
        return this.databaseClient.sql("""
                        select seq, tenant_id, payload, created, link, sender, sender_name from (
                            select seq, tenant_id, payload, created, link, sender, sender_name from s_notification.notification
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
        return this.databaseClient.sql("""
                        select seq, tenant_id, payload, created, link, sender, sender_name
                        from s_notification.notification where seq = :seq
                        """)
                .bind("seq", seq)
                .map((row, meta) -> read(row))
                .one();
    }

    /** The document as sent, plus what the table holds: number, organization, time of writing, link and sender. */
    private Notification read(Readable row) {
        Notification notification = this.objectMapper.readValue(row.get("payload", String.class), Notification.class);
        notification.setId(row.get("seq", Long.class));
        notification.setTenantId(row.get("tenant_id", String.class));
        notification.setCreated(row.get("created", LocalDateTime.class).toInstant(ZoneOffset.UTC));
        notification.setLink(row.get("link", String.class));
        String sender = row.get("sender", String.class);
        if (sender == null) {
            notification.setSender(null);
        } else {
            String[] typeAndId = sender.split(":", 2);
            notification.setSender(new Sender(typeAndId[0], typeAndId[1], row.get("sender_name", String.class)));
        }
        return notification;
    }
}
