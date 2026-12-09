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

import graal.systems.system.Change;
import graal.systems.system.DataWarehouse;
import graal.systems.core.Tenant;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import reactor.core.publisher.Mono;

import java.util.List;

public interface ChangeRepositoryAdapter {

    Mono<Page<Change>> findChanges(Tenant tenant, DataWarehouse dataWarehouse, Pageable pageable);

    Mono<Void> addChanges(Tenant tenant, DataWarehouse dataWarehouse, List<Change> changes);

}
