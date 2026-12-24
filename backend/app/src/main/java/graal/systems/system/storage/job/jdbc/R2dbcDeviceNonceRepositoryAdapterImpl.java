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
 * {@link DeviceNonceRepositoryAdapter} on {@code s_system.device_nonce} (audit R3.6, debt 38).
 *
 * <p>{@code insert … on conflict do nothing} on the {@code (device_id, nonce)} primary key: the
 * number of rows written says whether the nonce was new. Atomic on the server side, so correct between
 * concurrent replicas.</p>
 *
 * <p>Purge: at most once per {@link #PURGE_EVERY} and per replica, on the occasion of a
 * consumption, of rows older than twice the validity window. Beyond that, the signed
 * date is enough to refuse a replay: the row is of no further use. Several replicas purging
 * at the same time delete the same rows, without conflict.</p>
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
