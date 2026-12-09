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

    // --- 2026-10-19 : la couche de gouvernance (additifs, NON_EMPTY par FieldMixin) ---------------
    /** Liste fermée ({@link #CLASSIFICATIONS}), lue par les futures politiques du moteur (OPA). */
    private String classification;
    private List<String> tags;
    private List<GlossaryTermRef> glossaryTerms;
    /** {@code active} ou {@code dropped} (disparue du schéma du moteur). */
    private String status;
    private Instant droppedAt;
    private String trinoType;
    private Integer position;

    public static final java.util.Set<String> CLASSIFICATIONS = java.util.Set.of("public", "internal", "confidential", "sensitive", "pii");
}
