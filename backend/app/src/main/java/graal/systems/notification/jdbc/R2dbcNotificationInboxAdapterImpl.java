package graal.systems.notification.jdbc;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.notification.Notification;
import graal.systems.notification.adapter.NotificationInboxAdapter;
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
 * {@link NotificationInboxAdapter} sur {@code s_notification.notification} (audit R3.6).
 *
 * <p>La purge suit l'écriture, dans la même chaîne : au-delà de {@code keep} lignes pour un
 * destinataire, les plus anciennes partent. La table reste donc bornée à {@code keep} lignes par
 * destinataire, sans tâche de fond — ce que faisait la liste en mémoire, en partagé.</p>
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
        // Sérialisation en mémoire, rien de bloquant : Mono.defer, pas fromCallable.
        return Mono.defer(() -> Mono.just(this.objectMapper.writeValueAsString(notification)))
                .flatMap(payload -> this.databaseClient.sql("""
                                insert into s_notification.notification (tenant_id, recipient, payload, created)
                                values (:tenant_id, :recipient, :payload, :created)
                                returning seq
                                """)
                        .bind("tenant_id", tenantId)
                        .bind("recipient", notification.getTo())
                        .bind("payload", payload)
                        // colonnes `timestamp` sans fuseau : on écrit l'UTC (voir GraalApplication#main)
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

    @Override
    public Flux<Notification> latest(String recipient, int limit) {
        return this.databaseClient.sql("""
                        select payload from (
                            select seq, payload from s_notification.notification
                            where recipient = :recipient
                            order by seq desc limit :limit
                        ) recentes order by seq asc
                        """)
                .bind("recipient", recipient)
                .bind("limit", limit)
                .map((row, meta) -> row.get("payload", String.class))
                .all()
                .map(this::read);
    }

    @Override
    public Mono<Notification> find(long seq) {
        return this.databaseClient.sql("select payload from s_notification.notification where seq = :seq")
                .bind("seq", seq)
                .map((row, meta) -> row.get("payload", String.class))
                .one()
                .map(this::read);
    }

    private Notification read(String payload) {
        return this.objectMapper.readValue(payload, Notification.class);
    }
}
