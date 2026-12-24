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
 * A result of the global search ({@code GET /search}), read from the SOURCE table of its type
 * (ADR 0043): never a separate index, hence never a deleted object.
 *
 * <p>{@code projectId}, {@code layerId} and {@code databaseId} are only used to decide the read
 * permission (a job is read through its project, a table through its catalog) and to build the console
 * link; they reveal nothing that reading the object does not already reveal.</p>
 */
public record SearchHit(String type, String id, String name, String description,
                        String projectId, String layerId, String databaseId, Instant updated) {

    public static final String PROJECT = "project";
    public static final String JOB = "job";
    public static final String WORKFLOW = "workflow";
    public static final String INFRASTRUCTURE = "infrastructure";
    public static final String ENDPOINT = "endpoint";
    /** A catalog: a layer ({@code s_meta.layer}). */
    public static final String CATALOG = "catalog";
    public static final String DATABASE = "database";
    public static final String TABLE = "table";

    /**
     * The ONLY types searched (ADR 0026, condition 2, extended to endpoints by ADR 0043). Never
     * {@code secret}, {@code identity} or {@code user}: neither in the query, nor as an option.
     */
    public static final List<String> TYPES = List.of(PROJECT, JOB, WORKFLOW, INFRASTRUCTURE, ENDPOINT, CATALOG, DATABASE, TABLE);

    /** The {@code result} body of a {@code Result} of the contract: a summary, contract keys (snake_case). */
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
