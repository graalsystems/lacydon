package graal.systems.system.port;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.system.Bucket;
import graal.systems.system.DataConnection;
import graal.systems.system.DataWarehouse;
import graal.systems.system.ManagedResource;
import graal.systems.system.Stream;
import reactor.core.publisher.Mono;

/**
 * La connexion que graal crée pour chacune de ses ressources de données GÉRÉES (ADR 0108) : entrepôt géré, flux géré,
 * bucket géré, rattachés à un projet. Toutes les opérations sont IDEMPOTENTES : appelées après une création, une
 * modification (changement de projet) ou au rattrapage du démarrage, elles amènent l'état à « une connexion de la
 * plateforme, dans le projet de la ressource » — ou aucune si la ressource n'a pas de projet.
 */
public interface ManagedConnectionsInputPort {

    /** La connexion de la ressource, créée si elle manque ; vide si la ressource n'est pas gérée ou sans projet. */
    Mono<DataConnection> ensure(Tenant tenant, DataWarehouse dataWarehouse);

    Mono<DataConnection> ensure(Tenant tenant, Stream stream);

    Mono<DataConnection> ensure(Tenant tenant, Bucket bucket);

    /** ADR 0120 : la connexion d'un magasin géré rattaché à un projet ; vide par défaut (aucune connexion). */
    default Mono<DataConnection> ensure(Tenant tenant, graal.systems.system.DataStore dataStore) {
        return Mono.empty();
    }

    /** La ressource part : sa connexion de la plateforme et le secret de celle-ci partent avec elle. */
    Mono<Void> forget(Tenant tenant, ManagedResource kind, String resourceId);

    /** L'identifiant de la connexion de la plateforme de cette ressource, ou vide. */
    Mono<String> connectionIdOf(Tenant tenant, ManagedResource kind, String resourceId);

    /** Le compte rendu d'un rattrapage : des COMPTES, jamais un identifiant ni une valeur. */
    record Report(long created, long present, long unattached, long removed, long failed) {
    }

    /** Toutes les ressources gérées de tous les locataires (rattrapage du démarrage, sur le leader). */
    Mono<Report> reconcile();
}
