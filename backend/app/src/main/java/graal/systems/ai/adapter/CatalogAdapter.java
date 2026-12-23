package graal.systems.ai.adapter;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Map;

/**
 * A catalog table ({@code meta}), read and described UNDER THE CALLER'S IDENTITY: the catalog permissions
 * ({@code /catalog/read}, {@code /catalog/edit}) apply as they are ({@code app} bridge).
 */
public interface CatalogAdapter {

    record FieldInfo(String name, String type, String description) {
    }

    record TableInfo(String layerId, String databaseId, String databaseName, String tableId, String name,
                     String technicalName, String description, List<FieldInfo> fields, Map<String, Object> metadata) {
    }

    Mono<TableInfo> table(Tenant tenant, String layerId, String databaseId, String table);

    /** Sets the table's description and merges {@code metadata} into its metadata. */
    Mono<TableInfo> describe(Tenant tenant, String layerId, String databaseId, String table, String description,
                             Map<String, Object> metadata);
}
