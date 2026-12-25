package graal.systems.system.adapter;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.core.catalog.TableDirectory;
import graal.systems.core.catalog.TableEngine;
import graal.systems.core.extension.LakeTable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.Set;

/**
 * What the catalog and the rights of the platform say of a table, for the decisions taken at each read (ADR 0133).
 *
 * <p>{@link #describe} and {@link #refresh} also answer for a table the catalog remembers although the engine no longer
 * has it (dropped): with its row, its columns and their classifications. Empty means that nobody has ever known this name.
 * A run may then create a table under an unknown name without asking the policy, but not over the name of a restricted
 * table that was dropped, whose files may still be there.</p>
 */
public interface LakeCatalogAdapter {

    /**
     * The table with every column the catalog has ever known of it: an old snapshot, or an old file, still holds a column
     * that is gone, and of a dropped table. Empty: nobody has ever known this name.
     */
    Mono<LakeTable> describe(Tenant tenant, TableEngine table);

    /**
     * The same, after reading the table again where the engine keeps it: for a table or a column that appeared since the last
     * synchronization. Empty: it does not exist there, and the catalog never knew it.
     */
    Mono<LakeTable> refresh(Tenant tenant, TableEngine table);

    /**
     * Where the other tables keep their files, those the engine has dropped included, when they share a place with
     * {@code table} or with {@code place}: the same directory, one above it or one under it. Dropping a table may leave its
     * files, and what is hidden of the table is still in them.
     *
     * @param table its name may be empty: {@code place} is then all that counts
     * @param place the start of a path ({@code s3://bucket/…}), or {@code null}
     */
    Flux<TableDirectory> sharing(Tenant tenant, TableEngine table, String place);

    /** May this principal ({@code user} or {@code client}) read this table? The groups of a person count. */
    Mono<Boolean> mayRead(Tenant tenant, String principalType, String principalId, TableEngine table);

    /**
     * Those of the tables this principal may read, with one reading of the rights and of the catalog: the same answer as
     * {@link #mayRead} for each, a table the catalog does not know included.
     */
    Flux<TableEngine> readableAmong(Tenant tenant, String principalType, String principalId, Set<TableEngine> tables);

    /** The groups a person is a member of. */
    Flux<String> groupsOf(Tenant tenant, String userId);
}
