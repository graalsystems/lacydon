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
 * La séquence des factures et avoirs, par année civile (décision D7, ADR 0098), dans {@code s_billing.identifier} :
 *
 * <ol>
 *   <li>{@code SELECT … FOR UPDATE} sur la ligne {@code invoice} — le compteur d'avant D7, gelé, qui ne sert plus que
 *       de VERROU : toutes les émissions de l'instance passent l'une après l'autre, quelle que soit l'année ;</li>
 *   <li>l'horloge est lue sous ce verrou (date du document, donc année de la séquence) ;</li>
 *   <li>{@code INSERT … ON CONFLICT DO UPDATE … RETURNING} sur la ligne {@code invoice:<année>} : crée la séquence
 *       de l'année à son premier document (rang 1), l'incrémente ensuite.</li>
 * </ol>
 * Les deux instructions s'exécutent dans la transaction de l'appelant (celle qui écrit la facture) : le verrou tient
 * jusqu'au commit, un rollback rend le rang. Ni {@code MAX()+1} (deux lecteurs lisent le même maximum), ni
 * {@code SEQUENCE} PostgreSQL (un {@code nextval} n'est pas rendu au rollback : trou). Preuve :
 * {@code InvoiceNumberSequenceOnPostgresTest}.
 */
@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class R2DbcIdentifierGeneratorRepositoryAdapterImpl implements IdentifierGeneratorRepositoryAdapter {

    /** La ligne d'avant D7 : son {@code value} n'est plus incrémenté, elle sérialise les émissions. */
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
