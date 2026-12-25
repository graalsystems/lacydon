package graal.systems.meta.port;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.core.catalog.EngineTable;
import graal.systems.meta.CatalogSynchronization;
import reactor.core.publisher.Mono;

/**
 * The synchronization of the governance catalog with the technical catalog (2026-10-19).
 *
 * <p>Three triggers today (the request, the period, the end of any run), a fourth planned:
 * the events of a REST catalog (Polaris), through {@link #onTableChanged}.</p>
 */
public interface CatalogSyncInputPort {

    /** {@code POST /layers/{layer}/synchronization}: {@code /catalog/edit} permission on the layer; returns the report. */
    Mono<CatalogSynchronization> synchronize(Tenant tenant, String layer);

    /** {@code GET /layers/{layer}/synchronization}: {@code /catalog/read} permission on the layer. */
    Mono<CatalogSynchronization> lastSynchronization(Tenant tenant, String layer);

    /** The platform reconciliation (period, end of run): no permission check, under lease. */
    Mono<CatalogSynchronization> reconcile(Tenant tenant, String trigger);

    /**
     * The reconciliation of the {@code hive} layer (published metastores, ADR 0106, lot H2b): no permission check,
     * under its own lease; independent of the Iceberg technical catalog.
     */
    Mono<CatalogSynchronization> reconcileExternal(Tenant tenant, String trigger);

    /** The same, launched without being awaited (end of run: the run event does not wait for the catalog). */
    void requestReconcile(Tenant tenant, String trigger);

    /**
     * A technical catalog event on ONE table (creation, commit, deletion, schema
     * evolution): the table is re-read and carried over, or marked {@code dropped} if it no longer exists.
     * When another table has taken the name, a pass is requested and not awaited: only the whole list tells
     * whether the former one lives on under a new name.
     *
     * @return the table as the engine has it now, which the catalog may then not say yet; empty if it does not exist
     */
    Mono<EngineTable> onTableChanged(Tenant tenant, String namespace, String name);
}
