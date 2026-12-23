package graal.systems.meta;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import lombok.Data;
import lombok.NoArgsConstructor;

import java.io.Serializable;
import java.util.List;

/** A catalog table found by {@code GET /tables?search=} (F5.3): where it is, what matched. */
@Data
@NoArgsConstructor
public class TableSearchResult implements Serializable {
    private String layerId;
    private String layer;
    private String database;
    private String table;
    private String description;
    private List<String> matchedFields;
    private String qualityStatus;

    // 2026-10-19: the governance layer (additive, NON_EMPTY via TableSearchResultMixin).
    private String tableId;
    private String databaseId;
    private String qualifiedName;
    private String format;
    private String status;
    private graal.systems.core.catalog.CatalogPrincipal owner;
    private String certification;
    private List<String> tags;
    private List<String> classifications;

    public TableSearchResult(String layerId, String layer, String database, String table, String description,
                             List<String> matchedFields, String qualityStatus) {
        this.layerId = layerId;
        this.layer = layer;
        this.database = database;
        this.table = table;
        this.description = description;
        this.matchedFields = matchedFields;
        this.qualityStatus = qualityStatus;
    }
}
