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
import graal.systems.system.PagedLogs;
import graal.systems.system.Table;
import graal.systems.core.FirewallRule;
import graal.systems.core.Secret;
import graal.systems.core.Tenant;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.List;

public interface DataWarehouseSchedulerAdapter {

    Mono<DataWarehouse> create(Tenant tenant, DataWarehouse dataWarehouse, Secret adminPassword, List<FirewallRule> rules);

    Mono<Void> start(Tenant tenant, DataWarehouse dataWarehouse);

    Mono<Void> stop(Tenant tenant, DataWarehouse dataWarehouse);

    Mono<Void> delete(Tenant tenant, DataWarehouse dataWarehouse);

    Mono<PagedLogs> getLogs(Tenant tenant, DataWarehouse dataWarehouse, String cursor);

    Mono<String> findStatus(Tenant tenant, DataWarehouse dataWarehouse);

    Mono<Void> update(Tenant tenant, DataWarehouse dataWarehouse);

    Flux<Table> findTables(Tenant tenant, DataWarehouse dataWarehouse, Secret password);
}
