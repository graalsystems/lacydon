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

import graal.systems.core.catalog.CatalogPrincipal;
import graal.systems.core.catalog.GlossaryTermRef;
import graal.systems.core.catalog.TableCertification;
import graal.systems.core.catalog.TableEngine;

import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.Map;

@Data
public class Table {
    private String id;
    private String name;
    private String type;
    private String description;
    private String technicalName;
    private String format;
    private URI uri;
    private URI publicUri;
    private Instant created;
    private Instant updated;
    private Metadata metadata;

    // --- 2026-10-19: the governance layer (additive, NON_EMPTY through TableMixin) ---------------
    /** Set by the synchronization with the technical catalog, never by a PATCH (MetaManager restores them). */
    private String qualifiedName;
    private TableEngine engine;
    /** {@code active} or {@code dropped} (gone from the technical catalog, kept with its governance). */
    private String status;
    private Instant droppedAt;
    /** The properties of the Iceberg table (JSONB column {@code properties}). */
    private Map<String, String> properties;
    /** Internal: the Iceberg metadata file seen at the last synchronization (never serialized). */
    private String engineMetadataLocation;
    /** Internal: the Iceberg table UUID, by which a renamed table is recognized (never serialized). */
    private String engineUuid;
    /** Internal: the name the engine renamed it from, and when; a name taken back soon after takes the row back. */
    private String engineFormerName;
    private Instant engineRenamedAt;
    private String qualityStatus;

    private CatalogPrincipal owner;
    private List<CatalogPrincipal> stewards;
    private List<String> tags;
    private List<GlossaryTermRef> glossaryTerms;
    private TableCertification certification;
}
