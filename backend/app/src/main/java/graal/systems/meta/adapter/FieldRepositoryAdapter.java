package graal.systems.meta.adapter;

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

import graal.systems.core.Tenant;
import graal.systems.core.Database;
import graal.systems.core.Field;
import graal.systems.core.Layer;
import graal.systems.core.Table;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

public interface FieldRepositoryAdapter {

    Flux<Field> findFields(Tenant tenant, Layer layer, Database database, Table table);

    Mono<Field> createField(Tenant tenant, Layer layer, Database database, Table table, Field field);

    Mono<Field> updateField(Tenant tenant, Layer layer, Database database, Table table, Field newField);

    Mono<Void> deleteFieldByIdOrName(Tenant tenant, Layer layer, Database database, Table table, String idOrName);

    Mono<Field> findFieldByIdOrName(Tenant tenant, Layer layer, Database database, Table table, String idOrName);

    /** Écrit SEULEMENT les colonnes techniques (type, type Trino, nullabilité, position, état) : voir TableRepositoryAdapter#updateTechnical. */
    Mono<Field> updateTechnical(Tenant tenant, Table table, Field field);
}
