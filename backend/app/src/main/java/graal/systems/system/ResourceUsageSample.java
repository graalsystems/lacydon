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

/**
 * Un relevé d'usage d'UN pod de {@code graal-run} (ADR 0053) : ce que l'API {@code metrics.k8s.io}
 * mesure pour lui, rattaché à l'unité de graal qui l'a créé — un run, un espace de travail ou un
 * endpoint de serving — par les labels que graal-api pose sur ses pods.
 *
 * @param scopeType     {@link #RUN}, {@link #WORKSPACE} ou {@link #ENDPOINT}
 * @param scopeId       l'identifiant du run, de l'espace ou de l'endpoint
 * @param projectId     le projet, s'il est connu (label {@code project_id})
 * @param jobId         le job d'un run (label {@code job_id})
 * @param at            l'instant du relevé, arrondi au pas de l'échantillonneur
 * @param cpuMillicores la somme des conteneurs du pod, en millicœurs
 * @param memoryBytes   la somme des conteneurs du pod (working set), en octets
 */
public record ResourceUsageSample(String tenantId, String scopeType, String scopeId, String projectId, String jobId,
                                  String pod, Instant at, long cpuMillicores, long memoryBytes) {

    public static final String RUN = "run";
    public static final String WORKSPACE = "workspace";
    public static final String ENDPOINT = "endpoint";
}
