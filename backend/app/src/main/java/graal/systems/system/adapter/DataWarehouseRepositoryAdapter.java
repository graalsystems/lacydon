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

import graal.systems.security.rbac.ReadableRows;
import graal.systems.system.DataWarehouse;
import graal.systems.core.Tenant;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

public interface DataWarehouseRepositoryAdapter {

    Mono<Page<DataWarehouse>> findDataWarehouses(Tenant tenant, Pageable pageable, ReadableRows readable);

    Mono<DataWarehouse> findDataWarehouseById(Tenant tenant, String id);

    Mono<DataWarehouse> updateDataWarehouse(Tenant tenant, DataWarehouse dataWarehouse);

    Mono<DataWarehouse> createDataWarehouse(Tenant tenant, DataWarehouse dataWarehouse);

    Mono<Void> deleteDataWarehouse(Tenant tenant, DataWarehouse dataWarehouse);

    Flux<DataWarehouse> findAllDataWarehouses(Tenant tenant);

    /**
     * ADR 0100 §4: the tenant's MANAGED warehouses deployed on an infrastructure and not stopped — their pods
     * count in {@code runs.cpu.max} / {@code runs.memory.max} (filtering by engine is up to the caller).
     */
    default Flux<DataWarehouse> findRunningManagedDataWarehouses(Tenant tenant) {
        return Flux.empty();
    }

    /** True if the warehouse is recorded as stopped (successful {@code POST …/stop}); empty if the row does not exist. */
    default Mono<Boolean> isDataWarehouseStopped(Tenant tenant, String id) {
        return Mono.just(false);
    }

    /** Records the DESIRED state: stopped after a successful stop, running before a resume. */
    default Mono<Void> markDataWarehouseStopped(Tenant tenant, String id, boolean stopped) {
        return Mono.empty();
    }

    /**
     * The id of the HELD secret (tenant vault, {@code HeldSecrets#DATAWAREHOUSE_MIGRATION_LABEL}) of the
     * migration account of a managed database (ADR 0100, addendum of 2026-11-12); empty if the database does not
     * have one yet (created before it: set at its next {@code start}) or if the row does not exist. Column never
     * read from a request body or returned.
     */
    default Mono<String> findMigrationSecretId(Tenant tenant, String id) {
        return Mono.empty();
    }

    /**
     * Sets the id ONLY if there is none yet (two concurrent resumes: only one wins); true if this
     * write set it.
     */
    default Mono<Boolean> setMigrationSecretIdIfAbsent(Tenant tenant, String id, String secretId) {
        return Mono.just(false);
    }

    /**
     * Clears the column ONLY if it still equals {@code expected} (its held secret has disappeared); true if this
     * write cleared it.
     */
    default Mono<Boolean> clearMigrationSecretId(Tenant tenant, String id, String expected) {
        return Mono.just(false);
    }

    /** The generation of the dedicated Trino's secret (0 at creation); empty if the warehouse does not exist. */
    default Mono<Integer> engineSecretGeneration(Tenant tenant, String id) {
        return Mono.just(0);
    }

    /**
     * Raises the generation (the engine's old secret stops being valid) and returns the new one; empty if the
     * warehouse does not exist.
     */
    default Mono<Integer> rotateEngineSecretGeneration(Tenant tenant, String id) {
        return Mono.just(0);
    }

    /**
     * Raises the generation ONLY if it still equals {@code expected} (rotation of a running engine, review of
     * 2026-11-11) and returns the new one; empty if it changed in the meantime (another rotation) or if the
     * warehouse does not exist.
     */
    default Mono<Integer> rotateEngineSecretGenerationFrom(Tenant tenant, String id, int expected) {
        return Mono.just(expected + 1);
    }

    /** Puts the generation back to {@code to} if it equals {@code from} (rotation whose Secret could not be rewritten). */
    default Mono<Void> restoreEngineSecretGeneration(Tenant tenant, String id, int from, int to) {
        return Mono.empty();
    }

    /** Records whether the dedicated engine now asks graal-api before each read (ADR 0133). */
    default Mono<Void> setEngineDecisions(Tenant tenant, String id, boolean decisions) {
        return Mono.empty();
    }
}
