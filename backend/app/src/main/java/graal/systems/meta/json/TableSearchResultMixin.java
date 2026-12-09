package graal.systems.meta.json;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/** Forme de {@code TableSearchResult} au contrat (lot L07) : snake_case. */
public abstract class TableSearchResultMixin {
    @JsonProperty("layer_id")
    private String layerId;
    @JsonProperty("matched_fields")
    private java.util.List<String> matchedFields;
    @JsonProperty("quality_status")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String qualityStatus;
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String description;

    // 2026-10-19 : champs additifs.
    @JsonProperty("table_id")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String tableId;
    @JsonProperty("database_id")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String databaseId;
    @JsonProperty("qualified_name")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String qualifiedName;
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String format;
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String status;
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private graal.systems.core.catalog.CatalogPrincipal owner;
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String certification;
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private java.util.List<String> tags;
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private java.util.List<String> classifications;
}
