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
import java.util.List;

/**
 * A resource that the social area can follow, comment on or put in a timeline
 * ({@code ResourceType} of the contract): its type, its id, its name, its creation date, and
 * the two resources that contain it — the direct <strong>parent</strong> (the project of a job, the
 * database of a table) and the topmost <strong>ancestor</strong> (the project, or the catalog of a
 * table). Both serve the timeline of a container and the read permission of resources that
 * have none of their own (a database, a table are read through their catalog).
 */
public record SocialResource(String type, String id, String name, Instant created,
                             String parentType, String parentId,
                             String ancestorType, String ancestorId) {

    public static final String CATALOG = "catalog";
    public static final String DATABASE = "database";
    public static final String JOB = "job";
    public static final String PROJECT = "project";
    public static final String TABLE = "table";
    public static final String USER = "user";
    public static final String WORKFLOW = "workflow";
    public static final String EXPERIMENT = "experiment";
    public static final String ENDPOINT = "endpoint";

    /** The values of {@code ResourceType} in the contract, in its order. */
    public static final List<String> TYPES = List.of(CATALOG, DATABASE, JOB, PROJECT, TABLE, USER, WORKFLOW, EXPERIMENT, ENDPOINT);

    public static boolean isType(String type) {
        return type != null && TYPES.contains(type);
    }
}
