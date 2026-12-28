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

    /** The page, WITHOUT state: for internal bridges, which do not read the cluster. */
    Mono<Page<DataWarehouse>> findDataWarehouses(Tenant tenant, Pageable pageable);

    /** The page of {@code GET /datawarehouses}: each state as in the detail, {@code unknown} if the infrastructure does not answer in time. */
    Mono<Page<DataWarehouse>> findDataWarehousesWithStatus(Tenant tenant, Pageable pageable);

    /** The dedicated Trinos of the tenant that the caller can read, the oldest first, WITHOUT state. */
    Flux<DataWarehouse> findTenantEngines(Tenant tenant);

    /** The tenant's Trino: the oldest {@code running} dedicated Trino (ADR 0104, lot 2); empty if there is none. */
    Mono<DataWarehouse> findTenantTrino(Tenant tenant);

    Mono<DataWarehouse> findDataWarehouseById(Tenant tenant, String id);

    Flux<Table> findTablesForDataWarehouse(Tenant tenant, DataWarehouse dataWarehouse);

    Mono<DataWarehouse> createDataWarehouse(Tenant tenant, DataWarehouse dataWarehouse);

    Mono<DataWarehouse> deleteDataWarehouseById(Tenant tenant, String id);

    /** {@code purge}: also removes the volumes of a managed database (ADR 0100); by default, they are kept. */
    default Mono<DataWarehouse> deleteDataWarehouseById(Tenant tenant, String id, boolean purge) {
        return deleteDataWarehouseById(tenant, id);
    }

    /** Starts a managed database (ADR 0100): the StatefulSet goes back to one replica; empty if the warehouse does not exist. */
    Mono<DataWarehouse> startDataWarehouse(Tenant tenant, String id);

    /** Stops a managed database: zero replicas, the volume remains. Empty if the warehouse does not exist. */
    Mono<DataWarehouse> stopDataWarehouse(Tenant tenant, String id);

    /**
     * ADR 0113, follow-up 3: rotates the secrets of a RUNNING dedicated Trino (generation, Secret, restart).
     * Empty if the warehouse does not exist. By default: feature off.
     */
    default Mono<DataWarehouse> rotateDataWarehouse(Tenant tenant, String id) {
        return Mono.error(new graal.systems.core.FeatureDisabledException("datawarehouse.engine-rotation"));
    }

    /**
     * ADR 0119: promotes an adopted PostgreSQL cluster (standby of a Zalando cluster): it leaves standby and becomes
     * writable. Empty if the warehouse does not exist. By default: feature off.
     */
    default Mono<DataWarehouse> promoteDataWarehouse(Tenant tenant, String id) {
        return Mono.error(new graal.systems.core.FeatureDisabledException("datawarehouse.adopted-cluster"));
    }

    /**
     * ADR 0100 (addendum) / ADR 0119: upgrades the PostgreSQL major version of a managed warehouse or a promoted
     * adopted cluster to the one the platform deploys. Empty if the warehouse does not exist. By default: feature
     * off.
     */
    default Mono<DataWarehouse> upgradeDataWarehouse(Tenant tenant, String id) {
        return Mono.error(new graal.systems.core.FeatureDisabledException("datawarehouse.managed-upgrade"));
    }

    Mono<DataWarehouse> updateDataWarehouse(Tenant tenant, DataWarehouse oldDataWarehouse, DataWarehouse newDataWarehouse);

    Mono<Page<Change>> findChangesForDataWarehouse(Tenant tenant, DataWarehouse dataWarehouse, Pageable pageable);

    Mono<DataWarehouse> createChangesForDataWarehouse(Tenant tenant, DataWarehouse dataWarehouse, Flux<Blob> changes);

    /** A READ statement on the warehouse, one page of results (ADR 0020 §5). */
    Mono<DataWarehouseQueryResult> queryDataWarehouse(Tenant tenant, DataWarehouse dataWarehouse, DataWarehouseQuery query);

    /**
     * The password of the MIGRATION account ({@code graal_migrate}) of a MANAGED database, for the Secret of a
     * {@code database-migration} run only (ADR 0100, addendum of 2026-11-12): refused if the job's IDENTITY
     * {@code identityId} does not have {@code /datawarehouse/edit} on the warehouse, never based on the
     * launcher's permission. Internal: no route returns it. By default: feature off.
     */
    default Mono<String> internalMigrationPassword(Tenant tenant, DataWarehouse dataWarehouse, String identityId) {
        return Mono.error(new graal.systems.core.FeatureDisabledException("datawarehouse.managed-database"));
    }
}
