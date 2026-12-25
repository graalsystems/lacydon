package graal.systems.system.port;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.core.catalog.TableEngine;
import graal.systems.core.extension.LakeReader;
import graal.systems.core.extension.LakeRestrictions;
import graal.systems.core.extension.LakeTableAccess;
import graal.systems.system.LakeSession;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.Map;
import java.util.Set;

/**
 * Who reads what in the lake of a tenant (ADR 0133): the same answers for a query of the engine and for the files opened
 * without it. An error always means that nothing may be read.
 */
public interface LakeAccessInputPort {

    /** False when no module narrows or records the reads: there is nothing to ask at each of them. */
    boolean isGoverned();

    /** The reader a session stands for, with the groups of a person. */
    Mono<LakeReader> readerOf(Tenant tenant, LakeSession session);

    /** Whether the rights of the platform let this session read the table; the caller checks that the table is the tenant's. */
    Mono<Boolean> mayRead(Tenant tenant, LakeSession session, TableEngine table);

    /** Those of the tables this session may read, in one question; the same answer as {@link #mayRead} for each. */
    Flux<TableEngine> readableAmong(Tenant tenant, LakeSession session, Set<TableEngine> tables);

    /**
     * What the reader sees of a table they may read.
     *
     * @param engineColumns the columns the engine names, hidden ones included, with their types; empty when no engine is
     *                      asking: the answer then covers every column the catalog knows
     */
    Mono<LakeRestrictions> restrictionsOf(Tenant tenant, LakeReader reader, TableEngine table, Map<String, String> engineColumns);

    /**
     * The same over every column the catalog knows, plus the ones named here: for a read that only names columns, without
     * their types. A column the catalog has not heard of is part of the table the policy is asked about.
     */
    Mono<LakeRestrictions> restrictionsNaming(Tenant tenant, LakeReader reader, TableEngine table, Set<String> columns);

    /**
     * What the reader sees of the table as a whole, for a read that tells the values of all its columns: the table is read
     * again where the engine keeps it. One the engine has dropped is judged on what the catalog remembers of it; a name
     * nobody has ever known is an error, never an authorisation.
     */
    Mono<LakeRestrictions> restrictionsOfWholeTable(Tenant tenant, LakeReader reader, TableEngine table);

    /** The identifier of the table in the catalog, for what is recorded of a read; empty when the catalog does not know it. */
    Mono<String> tableIdOf(Tenant tenant, TableEngine table);

    /** Completes once every listener has accepted the read; to be waited for before anything is read. */
    Mono<Void> reading(LakeTableAccess access);
}
