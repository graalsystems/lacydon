package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

/**
 * Ce qu'une série de métriques agrège (ADR 0053) : les pods d'un run, de tous les runs d'un job, de
 * tout un projet (runs, espaces et endpoints rattachés), de tout le locataire, d'un espace de travail
 * ou d'un endpoint. Toujours DANS un locataire : le locataire est un paramètre à part.
 */
public record MetricScope(Kind kind, String id) {

    public enum Kind { RUN, JOB, PROJECT, TENANT, WORKSPACE, ENDPOINT }

    public static MetricScope run(String runId) {
        return new MetricScope(Kind.RUN, runId);
    }

    public static MetricScope job(String jobId) {
        return new MetricScope(Kind.JOB, jobId);
    }

    public static MetricScope project(String projectId) {
        return new MetricScope(Kind.PROJECT, projectId);
    }

    public static MetricScope tenant() {
        return new MetricScope(Kind.TENANT, null);
    }

    public static MetricScope workspace(String workspaceId) {
        return new MetricScope(Kind.WORKSPACE, workspaceId);
    }

    public static MetricScope endpoint(String endpointId) {
        return new MetricScope(Kind.ENDPOINT, endpointId);
    }
}
