package graal.systems.meta.adapter;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.core.catalog.TableEngine;
import graal.systems.core.catalog.TablePreview;
import reactor.core.publisher.Mono;

/**
 * L'aperçu d'une table du moteur par le Trino de la plateforme (2026-10-19), SOUS L'IDENTITÉ DE
 * L'APPELANT : le pont d'{@code app} passe par {@code queryDataWarehouse} de {@code system}, donc par son
 * droit {@code /datawarehouse/read}, sa garde « lecture seule », le contrôle du plan et ses plafonds.
 */
public interface TablePreviewAdapter {

    Mono<TablePreview> preview(Tenant tenant, TableEngine engine, int limit);

    /**
     * Vrai si l'APPELANT a le droit que l'aperçu exige ({@code /datawarehouse/read} sur l'entrepôt trino de la
     * plateforme pour ce locataire), sans lancer de requête (revue de sécurité du 2026-10-20) : les bornes
     * min/max des statistiques sont des valeurs de la table, elles suivent ce droit. Faux par défaut, et faux
     * quand il n'y a pas d'entrepôt trino (pas d'aperçu possible).
     */
    default Mono<Boolean> allowsPreview(Tenant tenant) {
        return Mono.just(false);
    }
}
