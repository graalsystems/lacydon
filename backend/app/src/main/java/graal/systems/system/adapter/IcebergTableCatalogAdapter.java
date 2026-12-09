package graal.systems.system.adapter;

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
 * Les tables Iceberg du namespace DU LOCATAIRE ({@code t_<locataire>}), lues dans le catalogue JDBC de la
 * plateforme (ADR 0020) pour le catalogue de gouvernance (lot L07, refait le 2026-10-19 : liste, table
 * seule, historique, statistiques). Aucune méthode ne prend de namespace : on ne lit jamais celui d'un
 * autre locataire.
 */
public interface IcebergTableCatalogAdapter {

    /** Faux sans catalogue configuré. */
    default boolean enabled() {
        return true;
    }

    /** Au plus {@code max} tables du namespace du locataire ; vide si le namespace n'existe pas. */
    Flux<EngineTable> listTables(Tenant tenant, int max);

    Mono<EngineTable> loadTable(Tenant tenant, String name);

    /** Les instantanés, du plus récent au plus ancien, au plus {@code limit} ; vide si la table n'existe pas. */
    Flux<TableSnapshot> snapshots(Tenant tenant, String name, int limit);

    /** Statistiques de l'instantané courant ; vide si la table n'existe pas. */
    Mono<TableStatistics> statistics(Tenant tenant, String name);
}
