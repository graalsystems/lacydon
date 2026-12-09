package graal.systems.system.adapter;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.DataWarehouse;
import graal.systems.core.Tenant;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

public interface DataWarehouseRepositoryAdapter {

    Mono<Page<DataWarehouse>> findDataWarehouses(Tenant tenant, Pageable pageable);

    Mono<DataWarehouse> findDataWarehouseById(Tenant tenant, String id);

    Mono<DataWarehouse> updateDataWarehouse(Tenant tenant, DataWarehouse dataWarehouse);

    Mono<DataWarehouse> createDataWarehouse(Tenant tenant, DataWarehouse dataWarehouse);

    Mono<Void> deleteDataWarehouse(Tenant tenant, DataWarehouse dataWarehouse);

    Flux<DataWarehouse> findAllDataWarehouses(Tenant tenant);

    /**
     * ADR 0100 §4 : les entrepôts GÉRÉS du locataire déployés sur une infrastructure et non arrêtés — leurs pods
     * comptent dans {@code runs.cpu.max} / {@code runs.memory.max} (le filtre par moteur est celui de l'appelant).
     */
    default Flux<DataWarehouse> findRunningManagedDataWarehouses(Tenant tenant) {
        return Flux.empty();
    }

    /** Vrai si l'entrepôt est noté arrêté ({@code POST …/stop} réussi) ; vide si la ligne n'existe pas. */
    default Mono<Boolean> isDataWarehouseStopped(Tenant tenant, String id) {
        return Mono.just(false);
    }

    /** Note l'état VOULU : arrêté après un arrêt réussi, en marche avant une reprise. */
    default Mono<Void> markDataWarehouseStopped(Tenant tenant, String id, boolean stopped) {
        return Mono.empty();
    }

    /**
     * L'identifiant du secret TENU (coffre du locataire, {@code HeldSecrets#DATAWAREHOUSE_MIGRATION_LABEL}) du compte de
     * migration d'une base gérée (ADR 0100, addendum du 2026-11-12) ; vide si la base n'en a pas encore (créée avant lui :
     * posé à son prochain {@code start}) ou si la ligne n'existe pas. Colonne jamais lue d'un corps de requête ni rendue.
     */
    default Mono<String> findMigrationSecretId(Tenant tenant, String id) {
        return Mono.empty();
    }

    /**
     * Pose l'identifiant SEULEMENT s'il n'y en a pas encore (deux reprises concurrentes : une seule gagne) ; vrai si cette
     * écriture l'a posé.
     */
    default Mono<Boolean> setMigrationSecretIdIfAbsent(Tenant tenant, String id, String secretId) {
        return Mono.just(false);
    }

    /** Vide la colonne SEULEMENT si elle vaut encore {@code expected} (son secret tenu a disparu) ; vrai si cette écriture l'a vidée. */
    default Mono<Boolean> clearMigrationSecretId(Tenant tenant, String id, String expected) {
        return Mono.just(false);
    }

    /** La génération du secret du Trino dédié (0 à la création) ; vide si l'entrepôt n'existe pas. */
    default Mono<Integer> engineSecretGeneration(Tenant tenant, String id) {
        return Mono.just(0);
    }

    /** Monte la génération (l'ancien secret du moteur cesse de valoir) et rend la nouvelle ; vide si l'entrepôt n'existe pas. */
    default Mono<Integer> rotateEngineSecretGeneration(Tenant tenant, String id) {
        return Mono.just(0);
    }

    /**
     * Monte la génération SEULEMENT si elle vaut encore {@code expected} (rotation d'un moteur en marche, revue du
     * 2026-11-11) et rend la nouvelle ; vide si elle a changé entre-temps (une autre rotation) ou si l'entrepôt n'existe pas.
     */
    default Mono<Integer> rotateEngineSecretGenerationFrom(Tenant tenant, String id, int expected) {
        return Mono.just(expected + 1);
    }

    /** Remet la génération à {@code to} si elle vaut {@code from} (rotation dont le Secret n'a pas pu être réécrit). */
    default Mono<Void> restoreEngineSecretGeneration(Tenant tenant, String id, int from, int to) {
        return Mono.empty();
    }
}
