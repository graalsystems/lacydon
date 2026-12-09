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
 * Une ressource que le volet social sait suivre, commenter ou mettre dans une timeline
 * ({@code ResourceType} du contrat) : son type, son identifiant, son nom, sa date de création, et
 * les deux ressources qui la contiennent — le <strong>parent</strong> direct (le projet d'un job, la
 * base d'une table) et l'<strong>ancêtre</strong> le plus haut (le projet, ou le catalogue d'une
 * table). Les deux servent à la timeline d'un conteneur et au droit de lecture des ressources qui
 * n'en portent pas en propre (une base, une table se lisent par leur catalogue).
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

    /** Les valeurs de {@code ResourceType} au contrat, dans son ordre. */
    public static final List<String> TYPES = List.of(CATALOG, DATABASE, JOB, PROJECT, TABLE, USER, WORKFLOW, EXPERIMENT, ENDPOINT);

    public static boolean isType(String type) {
        return type != null && TYPES.contains(type);
    }
}
