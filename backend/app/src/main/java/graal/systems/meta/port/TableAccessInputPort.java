package graal.systems.meta.port;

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

/**
 * Which engine tables of the catalog may be read ({@code /catalog/read} on the table, its database, its layer or
 * the tenant, ADR 0131): for the components that drive an engine. A table marked dropped is never one of them.
 */
public interface TableAccessInputPort {

    /** May this principal read this engine table? Groups included for a user. */
    Mono<Boolean> mayRead(Tenant tenant, String principalType, String principalId, TableEngine table);

    /** The engine tables this principal may read. */
    Flux<TableEngine> readableEngineTables(Tenant tenant, String principalType, String principalId);

    /** The engine tables the caller may read. */
    Flux<TableEngine> readableEngineTables(Tenant tenant);

    /**
     * What the catalog knows of this engine table, whoever asks: its row and every column it has ever had, dropped ones
     * and dropped tables included, with their classifications. No right is checked: this is for what enforces the rights,
     * never for an answer to a user. Empty: nobody has ever known this name.
     */
    Mono<LakeTable> knownTable(Tenant tenant, TableEngine table);

    /**
     * The directories of the other tables of the same engine namespace, dropped ones included, that are, hold or are inside
     * one of {@code table} or {@code place} (the start of a path, or {@code null}). As {@link #knownTable}, no right is
     * checked.
     */
    Flux<TableDirectory> sharing(Tenant tenant, TableEngine table, String place);
}
