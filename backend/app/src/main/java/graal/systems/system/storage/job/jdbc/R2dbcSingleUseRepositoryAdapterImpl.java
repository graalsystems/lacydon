package graal.systems.system.storage.job.jdbc;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.adapter.SingleUseRepositoryAdapter;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicLong;

/**
 * {@code s_system.single_use}: {@code insert … on conflict do nothing}, one row written = first use.
 * {@code timestamptz} column, bound through a UTC {@code OffsetDateTime} (like {@code job_schedule}):
 * the round trip is exact, without depending on the {@code timestamp} codec (ADR 0031). Purge of expired ones at
 * most once per minute and per replica, on insert — on the model of {@code device_nonce}.
 */
@Service
public class R2dbcSingleUseRepositoryAdapterImpl implements SingleUseRepositoryAdapter {

    static final Duration PURGE_EVERY = Duration.ofMinutes(1);
    /**
     * A token is only purged well after it expires: the replica that purges and the one that checks
     * do not have exactly the same clock. Purging right at expiry would open, on a lagging
     * replica, a window where the token, still valid for it, would no longer be marked consumed.
     */
    static final Duration PURGE_MARGIN = Duration.ofMinutes(5);

    private final DatabaseClient databaseClient;
    private final AtomicLong lastPurge = new AtomicLong();

    @Autowired
    public R2dbcSingleUseRepositoryAdapterImpl(DatabaseClient databaseClient) {
        this.databaseClient = databaseClient;
    }

    @Override
    public Mono<Boolean> claim(String purpose, String nonce, Instant expiresAt, Instant now) {
        Mono<Boolean> insert = this.databaseClient.sql("""
                        insert into s_system.single_use (purpose, nonce, expires_at)
                        values (:purpose, :nonce, :expires_at)
                        on conflict (purpose, nonce) do nothing
                        """)
                .bind("purpose", purpose)
                .bind("nonce", nonce)
                .bind("expires_at", utc(expiresAt))
                .fetch()
                .rowsUpdated()
                .map(rows -> rows == 1L);
        return purgeIfDue(now).then(insert);
    }

    private Mono<Void> purgeIfDue(Instant now) {
        long previous = this.lastPurge.get();
        long current = now.toEpochMilli();
        if (current - previous < PURGE_EVERY.toMillis() || !this.lastPurge.compareAndSet(previous, current)) {
            return Mono.empty();
        }
        return this.databaseClient.sql("delete from s_system.single_use where expires_at < :now")
                .bind("now", utc(now.minus(PURGE_MARGIN)))
                .fetch()
                .rowsUpdated()
                .then();
    }

    private static OffsetDateTime utc(Instant instant) {
        return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }
}
