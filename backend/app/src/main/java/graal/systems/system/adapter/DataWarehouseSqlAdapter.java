package graal.systems.system.adapter;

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

import graal.systems.core.Secret;
import graal.systems.core.Tenant;
import graal.systems.core.catalog.TableEngine;
import graal.systems.system.DataWarehouse;
import graal.systems.system.DataWarehouseQueryResult;
import graal.systems.system.SqlStatement;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.Table;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.Set;

/**
 * The SQL engines of a warehouse, as seen by the domain (ADR 0020, ADR 0021 D-O12).
 *
 * <ul>
 *   <li><strong>{@code trino}</strong>: a SCHEMA of the PLATFORM's Trino ({@code iceberg.t_<tenant>}),
 *       never a Trino deployed per tenant. The adapter maintains isolation: a query that reads
 *       a table outside this schema is refused.</li>
 *   <li><strong>external engines</strong> (PostgreSQL, Snowflake, Synapse…): direct JDBC, read-only
 *       connection, with the warehouse credentials.</li>
 * </ul>
 * Starburst is not among them: its legacy deployment (licensed, with a metastore proxy
 * pulled from docker.io) is cut off with a 501, license or not (debt 53, 2026-10-03).
 */
public interface DataWarehouseSqlAdapter {

    /** True if the platform's Trino is configured (URL set). */
    boolean isTrinoConfigured();

    /** The displayed version of a {@code trino} warehouse: that of the platform's Trino. */
    String trinoVersion();

    /**
     * The name of the cut-off feature (501) if the engine of this warehouse cannot be reached by
     * this installation — JDBC driver absent, Trino not configured; {@code null} otherwise.
     */
    String missingFeature(DataWarehouse dataWarehouse);

    /** The warehouse tables ({@code password}: opened secret of an external engine, otherwise {@code null}). */
    Flux<Table> findTables(Tenant tenant, DataWarehouse dataWarehouse, Secret password);

    /**
     * {@code query} for a caller who reads some tables of the lake only (ADR 0131), on a dedicated Trino: the
     * statement runs only if every table it names is in {@code readable}; {@code SHOW TABLES} lists them. Refused
     * by default.
     */
    default Mono<DataWarehouseQueryResult> queryRestricted(Tenant tenant, DataWarehouse dataWarehouse, Secret password,
                                                           SqlStatement statement, int page, int size, Set<TableEngine> readable) {
        return Mono.error(new graal.systems.core.ForbiddenException(StandardErrorCodes.DATAWAREHOUSE_TABLE_FORBIDDEN.getError("a table of this query", "")));
    }

    /**
     * A DEDICATED SQL engine (ADR 0100) whose coordinator is ready for Kubernetes but has not finished starting
     * ({@code /v1/info}: {@code "starting":true}, 2026-10-30); false for any other warehouse, and when unknown.
     */
    default Mono<Boolean> engineStarting(DataWarehouse dataWarehouse) {
        return Mono.just(false);
    }

    /** Executes an already classified read statement and returns ONE page of results. */
    Mono<DataWarehouseQueryResult> query(Tenant tenant, DataWarehouse dataWarehouse, Secret password,
                                         SqlStatement statement, int page, int size);

    /**
     * SQL job (F3.3, lot L05): an already classified READ, its whole result bounded to {@code maxRows}
     * rows (and to a character cap), under the job timeout. Same guards as {@link #query}. {@code jobId}: the job the
     * engine is told is reading (ADR 0133).
     */
    Mono<DataWarehouseQueryResult> queryForJob(Tenant tenant, DataWarehouse dataWarehouse, Secret password,
                                               SqlStatement statement, int maxRows, int timeoutSeconds, String jobId);

    /**
     * SQL job (F3.3, lot L05): writes the result of an already classified READ into the table {@code table}
     * of the warehouse schema ({@code CREATE TABLE … AS}) and returns the number of rows written. The platform
     * Trino only; the read is first checked by the plan guard (no table outside the schema), under the read-only
     * session user. {@code jobId}: as in {@link #queryForJob}.
     */
    Mono<Long> createTableAs(Tenant tenant, DataWarehouse dataWarehouse, SqlStatement statement,
                             String table, boolean replace, int timeoutSeconds, String jobId);
}
