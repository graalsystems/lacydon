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
import graal.systems.system.DataStore;
import graal.systems.system.DataStoreInspection;
import graal.systems.system.PagedLogs;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import reactor.core.publisher.Mono;

/** Les magasins gérés non SQL ({@code /datastores}, ADR 0120). */
public interface DataStoreManagerInputPort {

    /** Ceux que l'appelant lit, chacun avec son état ({@code unknown} si l'infrastructure ne répond pas à temps). */
    Mono<Page<DataStore>> findDataStores(Tenant tenant, Pageable pageable);

    /** Sous {@code /datastore/read} ; vide s'il n'existe pas. */
    Mono<DataStore> findDataStoreById(Tenant tenant, String id);

    Mono<DataStore> createDataStore(Tenant tenant, DataStore dataStore);

    /**
     * Le droit de créer un magasin ({@code /datastore/create} sur le locataire), contrôlé par le handler AVANT la lecture
     * du corps (revue du 2026-11-14) : vide si accordé, 403 sinon. {@link #createDataStore} le revérifie, avec le projet.
     */
    Mono<Void> requireDataStoreCreate(Tenant tenant);

    /**
     * Le droit de modifier le magasin {@code id} ({@code /datastore/edit}), contrôlé par le handler AVANT d'appliquer le
     * JSON Patch : un lecteur reçoit 403, jamais le 400 de la validation. Vide si accordé.
     */
    Mono<Void> requireDataStoreEdit(Tenant tenant, String id);

    /** {@code next} = le magasin patché ; un changement de {@code replication.replicas} vaut mise à l'échelle. */
    Mono<DataStore> updateDataStore(Tenant tenant, DataStore current, DataStore next);

    /** Vide s'il n'existe pas ; {@code purge} retire aussi les volumes. */
    Mono<DataStore> deleteDataStore(Tenant tenant, String id, boolean purge);

    Mono<DataStore> startDataStore(Tenant tenant, String id);

    Mono<DataStore> stopDataStore(Tenant tenant, String id);

    Mono<PagedLogs> getLogs(Tenant tenant, String id, String cursor);

    Mono<DataStoreInspection> inspectDataStore(Tenant tenant, String id);

    /**
     * Le compte qu'un RUN reçoit pour le magasin {@code id} qu'il lie (ADR 0120 §4, liaisons implicites du low-code),
     * décidé par l'IDENTITÉ du job ({@code identityId}), jamais par le lanceur : lecture → compte en lecture seule si
     * l'identité a {@code /datastore/read} (Neo4j Community, un seul compte : {@code /datastore/edit}) ; écriture
     * ({@code write}) → compte d'écriture si elle a {@code /datastore/edit} (modèle de {@code targetDatabaseAccount}).
     * Sinon, magasin inconnu ou pas déployé : 400 {@code JOB_INVALID} qui le nomme. Interne : aucun contrôle de
     * l'appelant (l'ordonnanceur, sous le système).
     */
    Mono<graal.systems.system.DataStoreRunAccount> internalRunAccount(Tenant tenant, String id, String identityId, boolean write);
}
