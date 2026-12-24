package io.r2dbc.postgresql.codec;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.jdbc.r2dbc.GraalCodecRegistrar;
import io.netty.buffer.ByteBufAllocator;
import io.netty.buffer.UnpooledByteBufAllocator;
import io.r2dbc.postgresql.extension.CodecRegistrar;
import io.r2dbc.postgresql.extension.Extension;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.ServiceLoader;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Proves that graal's {@link Instant} codec is indeed the one that wins, and that it wins through the driver's
 * public API and not by classpath shadowing.
 * <p>
 * The name {@code ForkedClassesWinTest} is the one planned by {@code .claude/agents/java-merge.md}.
 * At S1 only one R2DBC "fork" remains (the Instant codec), and it is no longer one:
 * see {@code docs/adr/0008-boot-4-java-25.md}.
 */
class ForkedClassesWinTest {

    private static final ByteBufAllocator ALLOCATOR = UnpooledByteBufAllocator.DEFAULT;

    /** No upstream class is shadowed: they all come from their original jar. */
    @Test
    void no_upstream_class_is_shadowed() throws Exception {
        assertThat(jarDe(InstantCodec.class)).contains("r2dbc-postgresql");
        assertThat(jarDe(Class.forName("org.springframework.r2dbc.core.DefaultDatabaseClient")))
                .contains("spring-r2dbc");
        assertThat(jarDe(GraalInstantCodec.class)).doesNotContain("r2dbc-postgresql");
    }

    /** The fork {@code org.springframework.data.r2dbc.core.DatabaseClient} no longer exists anywhere. */
    @Test
    void the_spring_data_DatabaseClient_is_gone() {
        assertThat(isAbsent("org.springframework.data.r2dbc.core.DatabaseClient")).isTrue();
        assertThat(isAbsent("org.springframework.data.r2dbc.core.DefaultDatabaseClient")).isTrue();
    }

    /** The registrar is discoverable by {@code ServiceLoader} (driver auto-detection). */
    @Test
    void the_registrar_is_declared_in_META_INF_services() {
        List<Extension> extensions = new ArrayList<>();
        ServiceLoader.load(Extension.class).forEach(extensions::add);

        assertThat(extensions).anyMatch(GraalCodecRegistrar.class::isInstance);
    }

    /** It registers at the HEAD of the registry, so ahead of the native {@link Instant} codec. */
    @Test
    void the_registrar_takes_precedence_over_the_native_codec() {
        SpyRegistry registry = new SpyRegistry();
        CodecRegistrar registrar = new GraalCodecRegistrar();

        Mono.from(registrar.register(null, ALLOCATOR, registry)).block();

        assertThat(registry.firstOnes).hasSize(1);
        assertThat(registry.firstOnes.get(0)).isInstanceOf(GraalInstantCodec.class);
        assertThat(registry.latest).isEmpty();
    }

    /**
     * The heart of the matter: an {@link Instant} parameter goes out with OID TIMESTAMP (1114) and not
     * TIMESTAMPTZ (1184) as the native codec does. The schema's columns are
     * {@code timestamp} without time zone.
     */
    @Test
    void an_Instant_is_encoded_as_TIMESTAMP_and_not_TIMESTAMPTZ() {
        Instant value = Instant.parse("2026-09-24T10:15:30Z");

        String ours = new GraalInstantCodec(ALLOCATOR, ZoneId::systemDefault).encode(value).toString();
        String nativeCodec = new InstantCodec(ALLOCATOR, ZoneId::systemDefault).encode(value).toString();

        assertThat(ours).contains("type=" + PostgresqlObjectId.TIMESTAMP.getObjectId());
        assertThat(nativeCodec).contains("type=" + PostgresqlObjectId.TIMESTAMPTZ.getObjectId());
    }

    private static String jarDe(Class<?> type) {
        return type.getProtectionDomain().getCodeSource().getLocation().toString();
    }

    private static boolean isAbsent(String fqcn) {
        try {
            Class.forName(fqcn);
            return false;
        } catch (ClassNotFoundException e) {
            return true;
        }
    }

    private static final class SpyRegistry implements CodecRegistry {

        private final List<Codec<?>> firstOnes = new ArrayList<>();

        private final List<Codec<?>> latest = new ArrayList<>();

        @Override
        public void addFirst(Codec<?> codec) {
            this.firstOnes.add(codec);
        }

        @Override
        public void addLast(Codec<?> codec) {
            this.latest.add(codec);
        }

        @Override
        public Iterator<Codec<?>> iterator() {
            return this.firstOnes.iterator();
        }
    }
}
