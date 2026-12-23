package graal.systems.jdbc.r2dbc;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import io.netty.buffer.ByteBufAllocator;
import io.r2dbc.postgresql.api.PostgresqlConnection;
import io.r2dbc.postgresql.codec.CodecRegistry;
import io.r2dbc.postgresql.codec.GraalInstantCodec;
import io.r2dbc.postgresql.extension.CodecRegistrar;
import org.reactivestreams.Publisher;
import reactor.core.publisher.Mono;

import java.time.ZoneId;
import java.time.ZoneOffset;

/**
 * Registers {@link GraalInstantCodec} at the head of the registry, before the native {@link java.time.Instant}
 * codec of r2dbc-postgresql.
 * <p>
 * Discovered automatically by {@code ServiceLoader} (see
 * {@code META-INF/services/io.r2dbc.postgresql.extension.Extension}): auto-detection of
 * extensions is active by default, including when the {@code ConnectionFactory} is built from
 * an R2DBC URL by Spring Boot.
 * <p>
 * The time zone used when decoding is <strong>UTC, fixed</strong> (ADR 0031, step 1, 2026-10-03):
 * the codec writes in UTC, it reads back in UTC. Before, {@link ZoneId#systemDefault()}: right under
 * {@code GraalApplication.main()} (which forces UTC), shifted by one or two hours outside it — unit
 * tests under surefire, context started by {@code application()}, workstation in {@code Europe/Paris}.
 */
public final class GraalCodecRegistrar implements CodecRegistrar {

    @Override
    public Publisher<Void> register(PostgresqlConnection connection, ByteBufAllocator allocator, CodecRegistry registry) {
        return Mono.fromRunnable(() -> registry.addFirst(new GraalInstantCodec(allocator, () -> ZoneOffset.UTC)));
    }
}
