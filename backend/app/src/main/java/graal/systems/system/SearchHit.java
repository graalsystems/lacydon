package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Un résultat de la recherche globale ({@code GET /search}), lu dans la table SOURCE de son type
 * (ADR 0043) : jamais un index séparé, donc jamais un objet supprimé.
 *
 * <p>{@code projectId}, {@code layerId} et {@code databaseId} ne servent qu'à décider du droit de
 * lecture (un job se lit par son projet, une table par son catalogue) et à construire le lien de la
 * console ; ils ne révèlent rien que la lecture de l'objet ne révèle déjà.</p>
 */
public record SearchHit(String type, String id, String name, String description,
                        String projectId, String layerId, String databaseId, Instant updated) {

    public static final String PROJECT = "project";
    public static final String JOB = "job";
    public static final String WORKFLOW = "workflow";
    public static final String INFRASTRUCTURE = "infrastructure";
    public static final String ENDPOINT = "endpoint";
    /** Un catalogue : une couche ({@code s_meta.layer}). */
    public static final String CATALOG = "catalog";
    public static final String DATABASE = "database";
    public static final String TABLE = "table";

    /**
     * Les SEULS types cherchés (ADR 0026, condition 2, élargie aux endpoints par l'ADR 0043). Jamais
     * {@code secret}, {@code identity} ni {@code user} : ni dans la requête, ni en option.
     */
    public static final List<String> TYPES = List.of(PROJECT, JOB, WORKFLOW, INFRASTRUCTURE, ENDPOINT, CATALOG, DATABASE, TABLE);

    /** Le corps {@code result} d'un {@code Result} du contrat : un résumé, clés du contrat (snake_case). */
    public Map<String, Object> summary() {
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("id", this.id);
        summary.put("name", this.name);
        if (this.description != null && !this.description.isBlank()) {
            summary.put("description", this.description);
        }
        if (this.projectId != null) {
            summary.put("project_id", this.projectId);
        }
        if (this.layerId != null) {
            summary.put("layer_id", this.layerId);
        }
        if (this.databaseId != null) {
            summary.put("database_id", this.databaseId);
        }
        if (this.updated != null) {
            summary.put("updated", this.updated.toString());
        }
        return summary;
    }
}
