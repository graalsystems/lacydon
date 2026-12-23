package graal.systems.meta.adapter;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.core.catalog.EngineTable;
import graal.systems.core.catalog.TableSnapshot;
import graal.systems.core.catalog.TableStatistics;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * The TECHNICAL catalog seen from the governance catalog (2026-10-19): today the platform's Iceberg JDBC
 * catalog (ADR 0020), read by {@code system.iceberg} through the {@code app} bridge.
 *
 * <h2>Replaceable by an event-driven REST catalog</h2>
 * <p>Reconciliation ({@code CatalogSyncManager}) only knows this port: a complete list
 * ({@link #listTables}, the POLLING) and a single table ({@link #loadTable}). A REST catalog that emits
 * its changes (Polaris: creation, commit, deletion, schema evolution) only has to call
 * {@code CatalogSyncInputPort#onTableChanged} for each event: periodic reconciliation
 * then becomes a safety net, no longer the main path. Neither the model nor the contract changes.</p>
 *
 * <p>The namespace is ALWAYS that of the tenant ({@link #namespace}): the adapter refuses to read
 * another one (empty), whatever the governance catalog table carries.</p>
 */
public interface TechnicalCatalogAdapter {

    /** False: no technical catalog configured (operations answer 501 feature_disabled). */
    boolean enabled();

    /** The catalog name as Trino sees it ({@code iceberg}): the first segment of fully qualified names. */
    String engineCatalog();

    /** The Iceberg namespace (= Trino schema) of the tenant, {@code t_<tenant>}. */
    String namespace(Tenant tenant);

    /** All the tables of the tenant's namespace, at most {@code max} (one more signals truncation). */
    Flux<EngineTable> listTables(Tenant tenant, int max);

    /** A table of the tenant's namespace; empty if it does not exist (or no longer does). */
    Mono<EngineTable> loadTable(Tenant tenant, String namespace, String name);

    Flux<TableSnapshot> snapshots(Tenant tenant, String namespace, String name, int limit);

    Mono<TableStatistics> statistics(Tenant tenant, String namespace, String name);

    /** No technical catalog: everything is empty, {@link #enabled()} false. */
    TechnicalCatalogAdapter NONE = new TechnicalCatalogAdapter() {
        @Override
        public boolean enabled() {
            return false;
        }

        @Override
        public String engineCatalog() {
            return "iceberg";
        }

        @Override
        public String namespace(Tenant tenant) {
            return null;
        }

        @Override
        public Flux<EngineTable> listTables(Tenant tenant, int max) {
            return Flux.empty();
        }

        @Override
        public Mono<EngineTable> loadTable(Tenant tenant, String namespace, String name) {
            return Mono.empty();
        }

        @Override
        public Flux<TableSnapshot> snapshots(Tenant tenant, String namespace, String name, int limit) {
            return Flux.empty();
        }

        @Override
        public Mono<TableStatistics> statistics(Tenant tenant, String namespace, String name) {
            return Mono.empty();
        }
    };
}
