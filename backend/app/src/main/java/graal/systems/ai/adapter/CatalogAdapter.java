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
 * Une table du catalogue ({@code meta}), lue et décrite SOUS L'IDENTITÉ DE L'APPELANT : les droits du
 * catalogue ({@code /catalog/read}, {@code /catalog/edit}) s'appliquent tels quels (pont d'{@code app}).
 */
public interface CatalogAdapter {

    record FieldInfo(String name, String type, String description) {
    }

    record TableInfo(String layerId, String databaseId, String databaseName, String tableId, String name,
                     String technicalName, String description, List<FieldInfo> fields, Map<String, Object> metadata) {
    }

    Mono<TableInfo> table(Tenant tenant, String layerId, String databaseId, String table);

    /** Pose la description de la table et fusionne {@code metadata} dans ses métadonnées. */
    Mono<TableInfo> describe(Tenant tenant, String layerId, String databaseId, String table, String description,
                             Map<String, Object> metadata);
}
