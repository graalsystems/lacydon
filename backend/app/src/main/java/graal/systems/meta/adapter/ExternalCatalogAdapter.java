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
 * Les catalogues EXTERNES dont les tables sont publiées dans la couche {@code hive} du catalogue de gouvernance
 * (ADR 0106, lot H2b) : les connexions {@code hive-metastore} marquées {@code catalog_sync}, tous projets du
 * locataire. Fourni par un pont vers {@code system} ; absent, aucune source.
 */
public interface ExternalCatalogAdapter {

    /** Une connexion publiée : son identifiant, son projet, son nom (affiché). */
    record Source(String id, String projectId, String name) {
    }

    Flux<Source> sources(Tenant tenant);

    /** Au plus {@code max} tables (une de plus signale une liste tronquée) ; vide si la source n'est plus publiée. */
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
