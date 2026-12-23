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
 * What a metric series aggregates (ADR 0053): the pods of a run, of all the runs of a job, of
 * a whole project (runs, attached workspaces and endpoints), of the whole tenant, of a workspace
 * or of an endpoint. Always INSIDE a tenant: the tenant is a separate parameter.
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
