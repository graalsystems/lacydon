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

    /** Writes ONLY the technical columns (type, Trino type, nullability, position, state): see TableRepositoryAdapter#updateTechnical. */
    Mono<Field> updateTechnical(Tenant tenant, Table table, Field field);

    /** The engine renamed the column: same rule as {@code TableRepositoryAdapter#renameTechnical}. */
    Mono<Void> renameTechnical(Tenant tenant, Table table, Field field, String technicalName,
                               String formerName, java.time.Instant renamedAt);

    /** Writes the classification only where the column has none or one of {@code lower}. */
    Mono<Void> raiseClassification(Tenant tenant, Table table, Field field, String classification,
                                   java.util.Set<String> lower, java.time.Instant now);
}
