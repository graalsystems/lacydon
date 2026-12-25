package graal.systems.meta.json;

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

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

public abstract class TableMixin {

    @JsonProperty("technical_name")
    private String technicalName;

    // 2026-10-19: additive fields, ABSENT when empty (byte-for-byte contract, ADR 0014).
    @JsonProperty("qualified_name")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String qualifiedName;
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private graal.systems.core.catalog.TableEngine engine;
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String status;
    @JsonProperty("dropped_at")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private java.time.Instant droppedAt;
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private java.util.Map<String, String> properties;
    @JsonIgnore
    private String engineMetadataLocation;
    @JsonIgnore
    private String engineUuid;
    @JsonIgnore
    private String engineFormerName;
    @JsonIgnore
    private java.time.Instant engineRenamedAt;
    @JsonIgnore
    private String qualityStatus;
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private graal.systems.core.catalog.CatalogPrincipal owner;
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private java.util.List<graal.systems.core.catalog.CatalogPrincipal> stewards;
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private java.util.List<String> tags;
    @JsonProperty("glossary_terms")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private java.util.List<graal.systems.core.catalog.GlossaryTermRef> glossaryTerms;
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private graal.systems.core.catalog.TableCertification certification;
}
