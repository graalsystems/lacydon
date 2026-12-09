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
 * {@code s_system.single_use} : {@code insert … on conflict do nothing}, une ligne écrite = premier usage.
 * Colonne {@code timestamptz}, liée par {@code OffsetDateTime} en UTC (comme {@code job_schedule}) :
 * l'aller-retour est exact, sans dépendre du codec des {@code timestamp} (ADR 0031). Purge des expirés au
 * plus une fois par minute et par réplique, à l'insertion — sur le modèle de {@code device_nonce}.
 */
@Service
public class R2dbcSingleUseRepositoryAdapterImpl implements SingleUseRepositoryAdapter {

    static final Duration PURGE_EVERY = Duration.ofMinutes(1);
    /**
     * Un jeton n'est purgé que bien après son expiration : la réplique qui purge et celle qui vérifie
     * n'ont pas exactement la même horloge. Purger dès l'expiration ouvrirait, sur une réplique en
     * retard, une fenêtre où le jeton, encore valide pour elle, ne serait plus marqué consommé.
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
