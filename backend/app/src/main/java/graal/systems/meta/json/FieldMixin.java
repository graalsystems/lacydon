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

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

public abstract class FieldMixin {

    @JsonProperty("technical_name")
    private String technicalName;

    // 2026-10-19: additive fields, ABSENT when empty (byte-for-byte contract, ADR 0014).
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String classification;
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private java.util.List<String> tags;
    @JsonProperty("glossary_terms")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private java.util.List<graal.systems.core.catalog.GlossaryTermRef> glossaryTerms;
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String status;
    @JsonProperty("dropped_at")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private java.time.Instant droppedAt;
    @JsonProperty("trino_type")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String trinoType;
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private Integer position;
    @com.fasterxml.jackson.annotation.JsonIgnore
    private Integer engineFieldId;
    @com.fasterxml.jackson.annotation.JsonIgnore
    private String engineFormerName;
    @com.fasterxml.jackson.annotation.JsonIgnore
    private java.time.Instant engineRenamedAt;
}
