package graal.systems.security.rbac;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import reactor.core.publisher.Mono;

import java.util.Set;

/**
 * Which rows of a list the caller may read: all of them, those named by their own id, and those of the named
 * projects. Built from the one or two questions of the list, then carried into its query (ADR 0131).
 */
public record ReadableRows(boolean all, Set<String> ids, Set<String> projectIds) {

    public static final ReadableRows ALL = new ReadableRows(true, Set.of(), Set.of());

    public static final ReadableRows NONE = new ReadableRows(false, Set.of(), Set.of());

    /** What is granted on the rows themselves, and on projects; a right on the organization opens everything. */
    public static ReadableRows of(GrantedResources rows, GrantedResources projects) {
        return rows.all() || projects.all() ? ALL : new ReadableRows(false, rows.ids(), projects.ids());
    }

    /** The list of a thing without a project: `permission` on the row. */
    public static Mono<ReadableRows> ask(RbacService rbac, Tenant tenant, String type, String permission) {
        return rbac.grantedResources(tenant, type, permission)
                .map(rows -> of(rows, GrantedResources.NONE))
                .defaultIfEmpty(NONE);
    }

    /** `permission` on the row, or `projectPermission` on its project. */
    public static Mono<ReadableRows> ask(RbacService rbac, Tenant tenant, String type, String permission,
                                         String projectPermission) {
        // One question after the other: inside a transaction both go through the same connection.
        return rbac.grantedResources(tenant, type, permission)
                .flatMap(rows -> rows.all()
                        ? Mono.just(ALL)
                        : rbac.grantedResources(tenant, CommonActions.PROJECT, projectPermission)
                        .map(projects -> of(rows, projects)))
                .defaultIfEmpty(NONE);
    }

    /** True if no row at all can be read: there is nothing to query. */
    public boolean isEmpty() {
        return !this.all && this.ids.isEmpty() && this.projectIds.isEmpty();
    }

    /** For a registry that filters in memory: the row of this id, in this project. */
    public boolean covers(String id, String projectId) {
        return this.all || (id != null && this.ids.contains(id)) || (projectId != null && this.projectIds.contains(projectId));
    }
}
