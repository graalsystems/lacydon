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
 * Le catalogue TECHNIQUE vu du catalogue de gouvernance (2026-10-19) : aujourd'hui le catalogue JDBC
 * Iceberg de la plateforme (ADR 0020), lu par {@code system.iceberg} à travers le pont d'{@code app}.
 *
 * <h2>Remplaçable par un catalogue REST à événements</h2>
 * <p>La réconciliation ({@code CatalogSyncManager}) ne connaît que ce port : une liste complète
 * ({@link #listTables}, le POLLING) et une table seule ({@link #loadTable}). Un catalogue REST qui émet
 * ses changements (Polaris : création, commit, suppression, évolution de schéma) n'a qu'à appeler
 * {@code CatalogSyncInputPort#onTableChanged} pour chaque événement : la réconciliation périodique
 * devient alors un filet, plus le chemin principal. Ni le modèle ni le contrat ne changent.</p>
 *
 * <p>Le namespace est TOUJOURS celui du locataire ({@link #namespace}) : l'adaptateur refuse d'en lire un
 * autre (vide), quoi que porte la table du catalogue de gouvernance.</p>
 */
public interface TechnicalCatalogAdapter {

    /** Faux : pas de catalogue technique configuré (les opérations répondent 501 feature_disabled). */
    boolean enabled();

    /** Le nom du catalogue tel que Trino le voit ({@code iceberg}) : le premier segment des noms complets. */
    String engineCatalog();

    /** Le namespace Iceberg (= schéma Trino) du locataire, {@code t_<locataire>}. */
    String namespace(Tenant tenant);

    /** Toutes les tables du namespace du locataire, au plus {@code max} (une de plus signale la troncature). */
    Flux<EngineTable> listTables(Tenant tenant, int max);

    /** Une table du namespace du locataire ; vide si elle n'existe pas (ou plus). */
    Mono<EngineTable> loadTable(Tenant tenant, String namespace, String name);

    Flux<TableSnapshot> snapshots(Tenant tenant, String namespace, String name, int limit);

    Mono<TableStatistics> statistics(Tenant tenant, String namespace, String name);

    /** Aucun catalogue technique : tout est vide, {@link #enabled()} faux. */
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
