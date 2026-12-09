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
 * Prouve que le codec {@link Instant} de graal est bien celui qui gagne, et qu'il gagne par l'API
 * publique du pilote et non par un masquage de classpath.
 * <p>
 * Le nom {@code ForkedClassesWinTest} est celui prévu par {@code .claude/agents/java-merge.md}.
 * Au S1 il ne reste qu'un seul « fork » R2DBC (le codec Instant), et ce n'en est plus un :
 * voir {@code docs/adr/0008-boot-4-java-25.md}.
 */
class ForkedClassesWinTest {

    private static final ByteBufAllocator ALLOCATOR = UnpooledByteBufAllocator.DEFAULT;

    /** Aucune classe amont n'est masquée : elles viennent toutes de leur jar d'origine. */
    @Test
    void aucune_classe_amont_n_est_masquee() throws Exception {
        assertThat(jarDe(InstantCodec.class)).contains("r2dbc-postgresql");
        assertThat(jarDe(Class.forName("org.springframework.r2dbc.core.DefaultDatabaseClient")))
                .contains("spring-r2dbc");
        assertThat(jarDe(GraalInstantCodec.class)).doesNotContain("r2dbc-postgresql");
    }

    /** Le fork {@code org.springframework.data.r2dbc.core.DatabaseClient} n'existe plus nulle part. */
    @Test
    void le_DatabaseClient_de_spring_data_a_disparu() {
        assertThat(estAbsente("org.springframework.data.r2dbc.core.DatabaseClient")).isTrue();
        assertThat(estAbsente("org.springframework.data.r2dbc.core.DefaultDatabaseClient")).isTrue();
    }

    /** Le registrar est découvrable par {@code ServiceLoader} (auto-détection du pilote). */
    @Test
    void le_registrar_est_declare_dans_META_INF_services() {
        List<Extension> extensions = new ArrayList<>();
        ServiceLoader.load(Extension.class).forEach(extensions::add);

        assertThat(extensions).anyMatch(GraalCodecRegistrar.class::isInstance);
    }

    /** Il s'enregistre en TÊTE de registre, donc devant le codec {@link Instant} natif. */
    @Test
    void le_registrar_passe_devant_le_codec_natif() {
        RegistreEspion registre = new RegistreEspion();
        CodecRegistrar registrar = new GraalCodecRegistrar();

        Mono.from(registrar.register(null, ALLOCATOR, registre)).block();

        assertThat(registre.premiers).hasSize(1);
        assertThat(registre.premiers.get(0)).isInstanceOf(GraalInstantCodec.class);
        assertThat(registre.derniers).isEmpty();
    }

    /**
     * Le cœur du sujet : un paramètre {@link Instant} part avec l'OID TIMESTAMP (1114) et non
     * TIMESTAMPTZ (1184) comme le fait le codec natif. Les colonnes du schéma sont en
     * {@code timestamp} sans fuseau.
     */
    @Test
    void un_Instant_est_encode_en_TIMESTAMP_et_non_en_TIMESTAMPTZ() {
        Instant valeur = Instant.parse("2026-09-24T10:15:30Z");

        String notre = new GraalInstantCodec(ALLOCATOR, ZoneId::systemDefault).encode(valeur).toString();
        String natif = new InstantCodec(ALLOCATOR, ZoneId::systemDefault).encode(valeur).toString();

        assertThat(notre).contains("type=" + PostgresqlObjectId.TIMESTAMP.getObjectId());
        assertThat(natif).contains("type=" + PostgresqlObjectId.TIMESTAMPTZ.getObjectId());
    }

    private static String jarDe(Class<?> type) {
        return type.getProtectionDomain().getCodeSource().getLocation().toString();
    }

    private static boolean estAbsente(String fqcn) {
        try {
            Class.forName(fqcn);
            return false;
        } catch (ClassNotFoundException e) {
            return true;
        }
    }

    private static final class RegistreEspion implements CodecRegistry {

        private final List<Codec<?>> premiers = new ArrayList<>();

        private final List<Codec<?>> derniers = new ArrayList<>();

        @Override
        public void addFirst(Codec<?> codec) {
            this.premiers.add(codec);
        }

        @Override
        public void addLast(Codec<?> codec) {
            this.derniers.add(codec);
        }

        @Override
        public Iterator<Codec<?>> iterator() {
            return this.premiers.iterator();
        }
    }
}
