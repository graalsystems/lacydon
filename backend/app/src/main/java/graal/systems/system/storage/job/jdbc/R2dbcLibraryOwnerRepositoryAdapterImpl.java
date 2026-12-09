package graal.systems.system.storage.job.jdbc;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.adapter.LibraryOwnerRepositoryAdapter;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;

/** {@code s_system.library_owner} (dette 59). {@code created} en {@code timestamptz}, lié en UTC (ADR 0031). */
@Service
public class R2dbcLibraryOwnerRepositoryAdapterImpl implements LibraryOwnerRepositoryAdapter {

    private final DatabaseClient databaseClient;

    @Autowired
    public R2dbcLibraryOwnerRepositoryAdapterImpl(DatabaseClient databaseClient) {
        this.databaseClient = databaseClient;
    }

    @Override
    public Mono<Void> recordOwner(String tenantId, String libraryId, String owner, Instant created) {
        // la clé de la bibliothèque est tirée au hasard par le serveur : un conflit ne peut venir que
        // d'un rejeu, et ne réécrit pas le propriétaire
        return this.databaseClient.sql("""
                        insert into s_system.library_owner (tenant_id, library_id, owner, created)
                        values (:tenant_id, :library_id, :owner, :created)
                        on conflict (tenant_id, library_id) do nothing
                        """)
                .bind("tenant_id", tenantId)
                .bind("library_id", libraryId)
                .bind("owner", owner)
                .bind("created", OffsetDateTime.ofInstant(created, ZoneOffset.UTC))
                .then();
    }

    @Override
    public Mono<String> findOwner(String tenantId, String libraryId) {
        return this.databaseClient.sql("select owner from s_system.library_owner where tenant_id = :tenant_id and library_id = :library_id")
                .bind("tenant_id", tenantId)
                .bind("library_id", libraryId)
                .map((row, meta) -> row.get("owner", String.class))
                .one();
    }

    @Override
    public Mono<Void> forget(String tenantId, String libraryId) {
        return this.databaseClient.sql("delete from s_system.library_owner where tenant_id = :tenant_id and library_id = :library_id")
                .bind("tenant_id", tenantId)
                .bind("library_id", libraryId)
                .then();
    }
}
