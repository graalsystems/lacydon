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
 * {@link Instant} codec bound to {@code TIMESTAMP} (without time zone) instead of {@code TIMESTAMPTZ}.
 * <p>
 * All date columns of the graal schema are declared {@code timestamp} (Liquibase property
 * {@code timestamp.type}, 99 columns). The native r2dbc-postgresql codec sends {@link Instant}
 * parameters with the {@code TIMESTAMPTZ} OID (1184): PostgreSQL then applies a
 * {@code timestamptz -> timestamp} assignment conversion that depends on the {@code TimeZone} setting
 * of the server session. With the {@code TIMESTAMP} OID (1114), the write no longer depends on the server.
 * <p>
 * This is NOT a workaround for an upstream bug: it is a choice to align with the schema, which the
 * upstream project will never "fix". Getting rid of this codec therefore requires migrating the
 * columns to {@code timestamptz} (see {@code docs/adr/0008-boot-4-java-25.md}).
 * <p>
 * Unlike the 2021 fork, this class no longer shadows {@code io.r2dbc.postgresql.codec.InstantCodec}
 * on the classpath: it has a distinct name and is registered at the head of the registry by
 * {@link graal.systems.jdbc.r2dbc.GraalCodecRegistrar} (public API {@code CodecRegistry#addFirst}).
 * It stays in the {@code io.r2dbc.postgresql.codec} package because {@code AbstractTemporalCodec}
 * is package-private there.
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
     * {@code null}: this codec must never be the "default" decoder of a TIMESTAMP column
     * read without an explicit type ({@code row.get(i)}). The default stays {@link java.time.OffsetDateTime},
     * as in the 2021 fork.
     */
    @Override
    PostgresqlObjectId getDefaultType() {
        return null;
    }
}
