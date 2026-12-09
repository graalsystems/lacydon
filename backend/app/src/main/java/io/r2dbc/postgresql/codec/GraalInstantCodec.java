package io.r2dbc.postgresql.codec;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import io.r2dbc.postgresql.message.Format;
import io.r2dbc.postgresql.util.Assert;
import org.jspecify.annotations.Nullable;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.function.Supplier;

import static io.r2dbc.postgresql.codec.PostgresqlObjectId.TIMESTAMP;
import static io.r2dbc.postgresql.codec.PostgresqlObjectId.TIMESTAMP_ARRAY;

/**
 * Codec {@link Instant} lié à {@code TIMESTAMP} (sans fuseau) au lieu de {@code TIMESTAMPTZ}.
 * <p>
 * Toutes les colonnes de date du schéma graal sont déclarées {@code timestamp} (propriété Liquibase
 * {@code timestamp.type}, 99 colonnes). Le codec natif de r2dbc-postgresql envoie les paramètres
 * {@link Instant} avec l'OID {@code TIMESTAMPTZ} (1184) : PostgreSQL applique alors une conversion
 * d'affectation {@code timestamptz -> timestamp} qui dépend du réglage {@code TimeZone} de la
 * session serveur. Avec l'OID {@code TIMESTAMP} (1114), l'écriture ne dépend plus du serveur.
 * <p>
 * Ce n'est PAS un contournement de bug amont : c'est un choix d'alignement sur le schéma, que le
 * projet amont ne « corrigera » jamais. La disparition de ce codec passe donc par une migration des
 * colonnes en {@code timestamptz} (voir {@code docs/adr/0008-boot-4-java-25.md}).
 * <p>
 * Contrairement au fork de 2021, cette classe ne masque plus {@code io.r2dbc.postgresql.codec.InstantCodec}
 * dans le classpath : elle porte un nom distinct et est enregistrée en tête de registre par
 * {@link graal.systems.jdbc.r2dbc.GraalCodecRegistrar} (API publique {@code CodecRegistry#addFirst}).
 * Elle reste dans le paquet {@code io.r2dbc.postgresql.codec} parce que {@code AbstractTemporalCodec}
 * y est de visibilité paquet.
 */
public final class GraalInstantCodec extends AbstractTemporalCodec<Instant> {

    private final Supplier<ZoneId> zoneIdSupplier;

    public GraalInstantCodec(ByteBufAllocator byteBufAllocator, Supplier<ZoneId> zoneIdSupplier) {
        super(Instant.class, byteBufAllocator, TIMESTAMP, TIMESTAMP_ARRAY, PostgresqlDateTimeFormatter::toString);
        this.zoneIdSupplier = Assert.requireNonNull(zoneIdSupplier, "zoneIdSupplier must not be null");
    }

    @Override
    Instant doDecode(ByteBuf buffer, PostgresTypeIdentifier dataType, @Nullable Format format, Class<? extends Instant> type) {
        Assert.requireNonNull(buffer, "byteBuf must not be null");

        return decodeTemporal(buffer, dataType, format, Instant.class, temporal -> {

            if (temporal instanceof LocalDateTime) {
                ZoneId zoneId = this.zoneIdSupplier.get();
                ZoneOffset offset = zoneId.getRules().getOffset((LocalDateTime) temporal);
                return ((LocalDateTime) temporal).toInstant(offset);
            }

            if (temporal instanceof LocalDate) {
                ZoneId zoneId = this.zoneIdSupplier.get();

                return ((LocalDate) temporal).atStartOfDay(zoneId).toInstant();
            }

            return Instant.from(temporal);
        });
    }

    /**
     * {@code null} : ce codec ne doit jamais être le décodeur « par défaut » d'une colonne TIMESTAMP
     * lue sans type explicite ({@code row.get(i)}). Le défaut reste {@link java.time.OffsetDateTime},
     * comme dans le fork de 2021.
     */
    @Override
    PostgresqlObjectId getDefaultType() {
        return null;
    }
}
