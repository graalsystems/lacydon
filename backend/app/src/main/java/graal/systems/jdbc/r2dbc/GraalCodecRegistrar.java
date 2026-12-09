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
 * Enregistre {@link GraalInstantCodec} en tête du registre, devant le codec {@link java.time.Instant}
 * natif de r2dbc-postgresql.
 * <p>
 * Découvert automatiquement par {@code ServiceLoader} (voir
 * {@code META-INF/services/io.r2dbc.postgresql.extension.Extension}) : l'auto-détection des
 * extensions est active par défaut, y compris quand la {@code ConnectionFactory} est construite à
 * partir d'une URL R2DBC par Spring Boot.
 * <p>
 * Le fuseau utilisé au décodage est <strong>UTC, fixe</strong> (ADR 0031, étape 1, 2026-10-03) :
 * le codec écrit en UTC, il relit en UTC. Avant, {@link ZoneId#systemDefault()} : juste sous
 * {@code GraalApplication.main()} (qui force l'UTC), décalé d'une à deux heures hors de lui — tests
 * unitaires sous surefire, contexte démarré par {@code application()}, poste en {@code Europe/Paris}.
 */
public final class GraalCodecRegistrar implements CodecRegistrar {

    @Override
    public Publisher<Void> register(PostgresqlConnection connection, ByteBufAllocator allocator, CodecRegistry registry) {
        return Mono.fromRunnable(() -> registry.addFirst(new GraalInstantCodec(allocator, () -> ZoneOffset.UTC)));
    }
}
