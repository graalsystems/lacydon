package graal.systems.core;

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

import graal.systems.core.Metadata;
import lombok.Data;

import graal.systems.core.catalog.GlossaryTermRef;

import java.time.Instant;
import java.util.List;

@Data
public class Field {
    private String id;
    private String name;
    private String type;
    private Boolean nullable;
    private String description;
    private String technicalName;
    private Instant created;
    private Instant updated;
    private Metadata metadata;

    // --- 2026-10-19: the governance layer (additive, NON_EMPTY through FieldMixin) ---------------
    /** Closed list ({@link #CLASSIFICATIONS}), read by the future engine policies (OPA). */
    private String classification;
    private List<String> tags;
    private List<GlossaryTermRef> glossaryTerms;
    /** {@code active} or {@code dropped} (gone from the engine schema). */
    private String status;
    private Instant droppedAt;
    private String trinoType;
    private Integer position;
    /** Internal: the Iceberg field id, by which a renamed column is recognized (never serialized). */
    private Integer engineFieldId;
    /** Internal: the name the engine renamed it from, and when; a name taken back soon after takes the row back. */
    private String engineFormerName;
    private Instant engineRenamedAt;

    public static final java.util.Set<String> CLASSIFICATIONS = java.util.Set.of("public", "internal", "confidential", "sensitive", "pii");
}
