package graal.systems.system.storage.job.jdbc;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.adapter.DeviceNonceRepositoryAdapter;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicLong;

/**
 * {@link DeviceNonceRepositoryAdapter} sur {@code s_system.device_nonce} (audit R3.6, dette 38).
 *
 * <p>{@code insert … on conflict do nothing} sur la clé primaire {@code (device_id, nonce)} : le
 * nombre de lignes écrites dit si le nonce était neuf. Atomique côté serveur, donc juste entre
 * répliques concurrentes.</p>
 *
 * <p>Purge : au plus une fois par {@link #PURGE_EVERY} et par réplique, à l'occasion d'une
 * consommation, des lignes plus anciennes que deux fois la fenêtre de validité. Au-delà, la date
 * signée suffit à refuser un rejeu : la ligne ne sert plus à rien. Plusieurs répliques qui purgent
 * en même temps suppriment les mêmes lignes, sans conflit.</p>
 */
@Service
public class R2dbcDeviceNonceRepositoryAdapterImpl implements DeviceNonceRepositoryAdapter {

    static final Duration PURGE_EVERY = Duration.ofMinutes(1);

    private final DatabaseClient databaseClient;
    private final AtomicLong lastPurge = new AtomicLong();

    @Autowired
    public R2dbcDeviceNonceRepositoryAdapterImpl(DatabaseClient databaseClient) {
        this.databaseClient = databaseClient;
    }

    @Override
    public Mono<Boolean> claim(String deviceId, String nonce, Instant seenAt, Instant purgeBefore) {
        Mono<Boolean> insert = this.databaseClient.sql("""
                        insert into s_system.device_nonce (device_id, nonce, seen_at)
                        values (:device_id, :nonce, :seen_at)
                        on conflict (device_id, nonce) do nothing
                        """)
                .bind("device_id", deviceId)
                .bind("nonce", nonce)
                .bind("seen_at", utc(seenAt))
                .fetch()
                .rowsUpdated()
                .map(rows -> rows == 1L);
        return purgeIfDue(seenAt, purgeBefore).then(insert);
    }

    private Mono<Void> purgeIfDue(Instant now, Instant purgeBefore) {
        long previous = this.lastPurge.get();
        long current = now.toEpochMilli();
        if (current - previous < PURGE_EVERY.toMillis() || !this.lastPurge.compareAndSet(previous, current)) {
            return Mono.empty();
        }
        return this.databaseClient.sql("delete from s_system.device_nonce where seen_at < :before")
                .bind("before", utc(purgeBefore))
                .fetch()
                .rowsUpdated()
                .then();
    }

    private static LocalDateTime utc(Instant instant) {
        return LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
    }
}
