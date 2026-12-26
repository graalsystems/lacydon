package graal.systems.iam.adapter;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * The existence of a tenant resource, for {@code POST /assignments} (2026-10-06): an assignment
 * is only set on a resource that exists. Resources live in the other contexts
 * (system, meta, iam): the implementation is a bridge of {@code graal.systems.app.bridge}, which reads their
 * repositories without a permission check — the permission to SHARE ({@code /<type>/grant}) is checked before.
 */
public interface ResourceRegistryAdapter {

    /**
     * True if the resource {@code (resourceType, resourceId)} exists in the tenant. A type that RBAC
     * never evaluates (no assignment could serve) returns a 400 error
     * {@code WRONG_TYPE_PARAMETER} which names {@code resource_type}.
     */
    Mono<Boolean> exists(Tenant tenant, String resourceType, String resourceId);

    /**
     * The resources that contain this one and whose {@code /<type>/grant} holder may therefore share it (a
     * catalog table: its database and its layer, ADR 0131). Empty for a flat resource and for an unknown id,
     * which tells a caller without the permission nothing about existence.
     */
    default Flux<String> ancestors(Tenant tenant, String resourceType, String resourceId) {
        return Flux.empty();
    }

    /**
     * The project that contains this resource, when the permission checks on it also accept what is held on that
     * project (job, workflow, experiment, endpoint, workspace). Empty otherwise and for an unknown id.
     */
    default Mono<String> projectOf(Tenant tenant, String resourceType, String resourceId) {
        return Mono.empty();
    }
}
