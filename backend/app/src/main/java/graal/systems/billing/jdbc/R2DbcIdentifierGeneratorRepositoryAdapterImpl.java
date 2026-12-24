package graal.systems.billing.jdbc;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.billing.InvoiceNumber;
import graal.systems.billing.adapter.IdentifierGeneratorRepositoryAdapter;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.function.Supplier;

/**
 * The sequence of invoices and credit notes, per calendar year (decision D7, ADR 0098), in
 * {@code s_billing.identifier}:
 *
 * <ol>
 *   <li>{@code SELECT … FOR UPDATE} on the {@code invoice} row — the pre-D7 counter, frozen, which now only
 *   serves
 *       as a LOCK: all the issues of the instance go one after the other, whatever the year;</li>
 *   <li>the clock is read under this lock (date of the document, hence year of the sequence);</li>
 *   <li>{@code INSERT … ON CONFLICT DO UPDATE … RETURNING} on the {@code invoice:<year>} row: creates the
 *   sequence
 *       of the year at its first document (rank 1), increments it afterwards.</li>
 * </ol>
 * Both statements run in the caller's transaction (the one that writes the invoice): the lock holds
 * until the commit, a rollback gives the rank back. Neither {@code MAX()+1} (two readers read the same maximum),
 * nor
 * a PostgreSQL {@code SEQUENCE} (a {@code nextval} is not given back on rollback: gap). Proof:
 * {@code InvoiceNumberSequenceOnPostgresTest}.
 */
@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class R2DbcIdentifierGeneratorRepositoryAdapterImpl implements IdentifierGeneratorRepositoryAdapter {

    /** The pre-D7 row: its {@code value} is no longer incremented, it serializes the issues. */
    static final String LOCK = "invoice";

    private final DatabaseClient databaseClient;

    static String yearKey(int year) {
        return LOCK + ":" + year;
    }

    @Override
    public Mono<InvoiceNumber> nextInvoiceNumber(Supplier<Instant> clock) {
        return this.databaseClient
                .sql("select \"value\" from s_billing.identifier where \"identifier\" = :identifier for update")
                .bind("identifier", LOCK)
                .map((row, meta) -> row.get("value", Long.class))
                .one()
                .flatMap(locked -> {
                    Instant issuedAt = clock.get();
                    int year = InvoiceNumber.yearOf(issuedAt);
                    return this.databaseClient
                            .sql("""
                                    insert into s_billing.identifier ("identifier", "value") values (:identifier, 1)
                                    on conflict ("identifier") do update set "value" = s_billing.identifier."value" + 1
                                    returning "value"
                                    """)
                            .bind("identifier", yearKey(year))
                            .map((row, meta) -> row.get("value", Long.class))
                            .one()
                            .map(rank -> InvoiceNumber.of(year, rank, issuedAt));
                });
    }
}
