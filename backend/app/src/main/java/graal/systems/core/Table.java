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

    // --- 2026-10-19 : la couche de gouvernance (additifs, NON_EMPTY par TableMixin) ---------------
    /** Posés par la synchronisation avec le catalogue technique, jamais par un PATCH (MetaManager les restaure). */
    private String qualifiedName;
    private TableEngine engine;
    /** {@code active} ou {@code dropped} (disparue du catalogue technique, gardée avec sa gouvernance). */
    private String status;
    private Instant droppedAt;
    /** Les propriétés de la table Iceberg (colonne JSONB {@code properties}). */
    private Map<String, String> properties;
    /** Interne : le fichier de métadonnées Iceberg vu à la dernière synchronisation (jamais sérialisé). */
    private String engineMetadataLocation;
    private String qualityStatus;

    private CatalogPrincipal owner;
    private List<CatalogPrincipal> stewards;
    private List<String> tags;
    private List<GlossaryTermRef> glossaryTerms;
    private TableCertification certification;
}
