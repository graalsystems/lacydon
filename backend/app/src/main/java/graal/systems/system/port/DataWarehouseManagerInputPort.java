package graal.systems.system.port;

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

import graal.systems.system.Change;
import graal.systems.system.DataWarehouse;
import graal.systems.system.DataWarehouseQuery;
import graal.systems.system.DataWarehouseQueryResult;
import graal.systems.system.Table;
import graal.systems.core.Blob;
import graal.systems.core.Tenant;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

public interface DataWarehouseManagerInputPort {

    /** La page, SANS état : pour les ponts internes, qui ne lisent pas le cluster. */
    Mono<Page<DataWarehouse>> findDataWarehouses(Tenant tenant, Pageable pageable);

    /** La page de {@code GET /datawarehouses} : chaque état comme au détail, {@code unknown} si l'infrastructure ne répond pas à temps. */
    Mono<Page<DataWarehouse>> findDataWarehousesWithStatus(Tenant tenant, Pageable pageable);

    /** Le Trino du locataire : le plus ancien Trino dédié {@code running} (ADR 0104, lot 2) ; vide s'il n'y en a pas. */
    Mono<DataWarehouse> findTenantTrino(Tenant tenant);

    Mono<DataWarehouse> findDataWarehouseById(Tenant tenant, String id);

    Flux<Table> findTablesForDataWarehouse(Tenant tenant, DataWarehouse dataWarehouse);

    Mono<DataWarehouse> createDataWarehouse(Tenant tenant, DataWarehouse dataWarehouse);

    Mono<DataWarehouse> deleteDataWarehouseById(Tenant tenant, String id);

    /** {@code purge} : retire aussi les volumes d'une base gérée (ADR 0100) ; par défaut, ils sont gardés. */
    default Mono<DataWarehouse> deleteDataWarehouseById(Tenant tenant, String id, boolean purge) {
        return deleteDataWarehouseById(tenant, id);
    }

    /** Démarre une base gérée (ADR 0100) : le StatefulSet repasse à une réplique ; vide si l'entrepôt n'existe pas. */
    Mono<DataWarehouse> startDataWarehouse(Tenant tenant, String id);

    /** Arrête une base gérée : zéro réplique, le volume reste. Vide si l'entrepôt n'existe pas. */
    Mono<DataWarehouse> stopDataWarehouse(Tenant tenant, String id);

    /**
     * ADR 0113, suite 3 : fait tourner les secrets d'un Trino dédié EN MARCHE (génération, Secret, redémarrage). Vide si
     * l'entrepôt n'existe pas. Par défaut : fonction coupée.
     */
    default Mono<DataWarehouse> rotateDataWarehouse(Tenant tenant, String id) {
        return Mono.error(new graal.systems.core.FeatureDisabledException("datawarehouse.engine-rotation"));
    }

    /**
     * ADR 0119 : promeut un cluster PostgreSQL adopté (standby d'un cluster Zalando) : il quitte le standby et devient
     * inscriptible. Vide si l'entrepôt n'existe pas. Par défaut : fonction coupée.
     */
    default Mono<DataWarehouse> promoteDataWarehouse(Tenant tenant, String id) {
        return Mono.error(new graal.systems.core.FeatureDisabledException("datawarehouse.adopted-cluster"));
    }

    /**
     * ADR 0100 (addendum) / ADR 0119 : monte la majeure PostgreSQL d'un entrepôt géré ou d'un cluster adopté promu vers celle que la
     * plateforme déploie. Vide si l'entrepôt n'existe pas. Par défaut : fonction coupée.
     */
    default Mono<DataWarehouse> upgradeDataWarehouse(Tenant tenant, String id) {
        return Mono.error(new graal.systems.core.FeatureDisabledException("datawarehouse.managed-upgrade"));
    }

    Mono<DataWarehouse> updateDataWarehouse(Tenant tenant, DataWarehouse oldDataWarehouse, DataWarehouse newDataWarehouse);

    Mono<Page<Change>> findChangesForDataWarehouse(Tenant tenant, DataWarehouse dataWarehouse, Pageable pageable);

    Mono<DataWarehouse> createChangesForDataWarehouse(Tenant tenant, DataWarehouse dataWarehouse, Flux<Blob> changes);

    /** Une instruction de LECTURE sur l'entrepôt, une page de résultat (ADR 0020 §5). */
    Mono<DataWarehouseQueryResult> queryDataWarehouse(Tenant tenant, DataWarehouse dataWarehouse, DataWarehouseQuery query);

    /**
     * Le mot de passe du compte de MIGRATION ({@code graal_migrate}) d'une base GÉRÉE, pour le seul Secret d'un run
     * {@code database-migration} (ADR 0100, addendum du 2026-11-12) : refusé si l'IDENTITÉ {@code identityId} du job n'a
     * pas {@code /datawarehouse/edit} sur l'entrepôt, jamais d'après le droit du lanceur. Interne : aucune route ne le rend.
     * Par défaut : fonction coupée.
     */
    default Mono<String> internalMigrationPassword(Tenant tenant, DataWarehouse dataWarehouse, String identityId) {
        return Mono.error(new graal.systems.core.FeatureDisabledException("datawarehouse.managed-database"));
    }
}
