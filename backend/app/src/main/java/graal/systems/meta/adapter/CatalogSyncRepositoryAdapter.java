package graal.systems.meta.adapter;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.meta.CatalogSynchronization;
import reactor.core.publisher.Mono;

import java.time.Duration;

/**
 * L'état de la synchronisation par locataire et par couche ({@code s_meta.catalog_sync}), qui est aussi le
 * BAIL entre répliques : une seule réplique synchronise un locataire à la fois.
 */
public interface CatalogSyncRepositoryAdapter {

    /**
     * Prend le bail si personne ne le tient (ou s'il a expiré) : une seule écriture atomique
     * ({@code insert … on conflict do update … where lease_until < now()}). Vrai si pris.
     */
    Mono<Boolean> tryLease(Tenant tenant, String layer, String owner, String trigger, Duration ttl);

    /** Le bail est tenu par un autre : la demande est notée, le détenteur rejouera une fois de plus. */
    Mono<Void> request(Tenant tenant, String layer);

    /** Rend le bail, écrit le compte rendu ; vrai si une demande est arrivée pendant le tour (à rejouer). */
    Mono<Boolean> release(Tenant tenant, String layer, String owner, CatalogSynchronization report);

    Mono<CatalogSynchronization> last(Tenant tenant, String layer);
}
