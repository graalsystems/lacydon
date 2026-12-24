package graal.systems.meta.adapter;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.core.catalog.EngineTable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.List;

/**
 * The EXTERNAL catalogs whose tables are published into the {@code hive} layer of the governance catalog
 * (ADR 0106, lot H2b): the {@code hive-metastore} connections marked {@code catalog_sync}, all projects of
 * the tenant. Provided by a bridge to {@code system}; absent, no source.
 */
public interface ExternalCatalogAdapter {

    /** A published connection: its identifier, its project, its name (displayed). */
    record Source(String id, String projectId, String name) {
    }

    Flux<Source> sources(Tenant tenant);

    /** At most {@code max} tables (one more signals a truncated list); empty if the source is no longer published. */
    Mono<List<EngineTable>> harvest(Tenant tenant, Source source, int max);

    ExternalCatalogAdapter NONE = new ExternalCatalogAdapter() {
        @Override
        public Flux<Source> sources(Tenant tenant) {
            return Flux.empty();
        }

        @Override
        public Mono<List<EngineTable>> harvest(Tenant tenant, Source source, int max) {
            return Mono.empty();
        }
    };
}
