package graal.systems.meta.port;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.meta.CatalogSynchronization;
import reactor.core.publisher.Mono;

/**
 * La synchronisation du catalogue de gouvernance avec le catalogue technique (2026-10-19).
 *
 * <p>Trois déclencheurs aujourd'hui (la demande, la période, la fin de tout run), un quatrième prévu :
 * les événements d'un catalogue REST (Polaris), par {@link #onTableChanged}.</p>
 */
public interface CatalogSyncInputPort {

    /** {@code POST /layers/{layer}/synchronization} : droit {@code /catalog/edit} sur la couche ; rend le compte rendu. */
    Mono<CatalogSynchronization> synchronize(Tenant tenant, String layer);

    /** {@code GET /layers/{layer}/synchronization} : droit {@code /catalog/read} sur la couche. */
    Mono<CatalogSynchronization> lastSynchronization(Tenant tenant, String layer);

    /** La réconciliation de la plateforme (période, fin de run) : sans contrôle de droit, sous bail. */
    Mono<CatalogSynchronization> reconcile(Tenant tenant, String trigger);

    /**
     * La réconciliation de la couche {@code hive} (métastores publiés, ADR 0106, lot H2b) : sans contrôle de droit,
     * sous son propre bail ; indépendante du catalogue technique Iceberg.
     */
    Mono<CatalogSynchronization> reconcileExternal(Tenant tenant, String trigger);

    /** La même, lancée sans être attendue (fin de run : l'événement du run n'attend pas le catalogue). */
    void requestReconcile(Tenant tenant, String trigger);

    /**
     * Un événement du catalogue technique sur UNE table (création, commit, suppression, évolution de
     * schéma) : la table est relue et reportée, ou marquée {@code dropped} si elle n'existe plus.
     */
    Mono<Void> onTableChanged(Tenant tenant, String namespace, String name);
}
