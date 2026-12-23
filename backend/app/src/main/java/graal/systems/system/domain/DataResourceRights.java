package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.RbacService;
import graal.systems.security.rbac.Scope;
import graal.systems.system.LowCodeCredentials;
import org.apache.commons.lang3.StringUtils;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Map;

/**
 * The permission to CREATE a tenant data resource — stream, warehouse, bucket — and to
 * ATTACH it to a project ({@code docs/adr/0096-permissions-on-data-resources.md}).
 *
 * <ul>
 *   <li><strong>Instantiating a managed resource</strong> (deployed Kafka/Pulsar stream, schema of the
 *       platform's Trino, bucket created on the infrastructure) consumes the platform's compute or
 *       storage: {@code /<r>/create} on the TENANT, and nothing else opens it.</li>
 *   <li><strong>Declaring an external resource</strong> (existing stream, external database, existing S3
 *       bucket): {@code /<r>/create} on the tenant, OR on the project named by the label
 *       {@link LowCodeCredentials#PROJECT_LABEL} — project roles carry it.</li>
 *   <li><strong>Attaching</strong> (setting or changing this label, at creation as at modification)
 *       additionally requires {@code /project/edit} on the targeted project — the rule that buckets and
 *       secrets already applied (review of 2026-09-30, item 2); removing it requires nothing more.</li>
 * </ul>
 *
 * <p>The creator becomes owner (Owner role on the resource); reading, using, modifying and
 * deleting are then decided on the resource, by assignment.</p>
 */
final class DataResourceRights {

    private DataResourceRights() {
    }

    /** The project named by the attachment label, or {@code null}. */
    static String project(Map<String, String> labels) {
        String project = labels == null ? null : labels.get(LowCodeCredentials.PROJECT_LABEL);
        return StringUtils.isBlank(project) ? null : project;
    }

    /**
     * {@code action} if the caller can create the resource: {@code createPermission} on the tenant,
     * or — EXTERNAL resource attached to a project — on that project; and {@code /project/edit} on the
     * targeted project when the resource is attached to it. Refusal: {@code UNAUTHORIZED} (403), recorded in the
     * audit log.
     */
    static <T> Mono<T> doIfCanCreate(RbacService rbac, Tenant tenant, String createPermission, boolean managed,
                                     Map<String, String> labels, Mono<T> action) {
        String project = project(labels);
        Scope onTenant = Scope.of(CommonActions.TENANT, tenant.getId(), createPermission);
        List<Scope> create = managed || project == null
                ? List.of(onTenant)
                : List.of(onTenant, Scope.of(CommonActions.PROJECT, project, createPermission));
        Mono<T> attached = project == null ? action
                : rbac.doIfPermission(tenant, CommonActions.PROJECT, project, CommonActions.PROJECT_EDIT, action);
        return rbac.doIfAnyPermissions(tenant, create, attached);
    }

    /**
     * Attachment on modification: setting or changing the label requires {@code /project/edit} on the
     * TARGETED project; removing or keeping it requires nothing more than the permission on the resource.
     */
    static <T> Mono<T> doIfCanAttach(RbacService rbac, Tenant tenant, Map<String, String> newLabels,
                                     Map<String, String> oldLabels, Mono<T> action) {
        String wanted = project(newLabels);
        String before = project(oldLabels);
        if (wanted == null || wanted.equals(before)) {
            return action;
        }
        return rbac.doIfPermission(tenant, CommonActions.PROJECT, wanted, CommonActions.PROJECT_EDIT, action);
    }
}
