package graal.systems.app.bridge;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.core.extension.TenantDataOwner;
import graal.systems.iam.adapter.LocalGroupRepositoryAdapter;
import graal.systems.iam.adapter.LocalIdentityProviderRepositoryAdapter;
import graal.systems.iam.adapter.LocalIdentityRepositoryAdapter;
import graal.systems.iam.adapter.LocalUserRepositoryAdapter;
import graal.systems.iam.adapter.RoleRepositoryAdapter;
import graal.systems.iam.adapter.ScimConfigurationRepositoryAdapter;
import graal.systems.system.port.RunRetentionManagerInputPort;
import graal.systems.system.port.TableMaintenanceInputPort;
import graal.systems.tenant.adapter.TenantDataPurgeAdapter;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * Erases what a deleted tenant leaves behind: its resources, its IAM rows, then every other row. See the javadoc of the port
 * {@link TenantDataPurgeAdapter}: it is the one that carries the measurement and the reasoning.
 *
 * <p>Each erasure is isolated: if one fails, the others are done anyway and the tenant
 * deletion completes. Data that remains is an inconvenience; a deletion that fails in the
 * middle leaves a tenant half dead, which is worse — that is the lesson of creation.</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class TenantDataPurge implements TenantDataPurgeAdapter {

    private final LocalUserRepositoryAdapter users;
    private final LocalGroupRepositoryAdapter groups;
    private final LocalIdentityRepositoryAdapter identities;
    private final LocalIdentityProviderRepositoryAdapter identityProviders;
    /**
     * The role assignments. Measured on 2026-11-03: the deleted tenant {@code client360} left 32
     * {@code s_iam.role_assignment} in dev and 33 in prod. A reused tenant identifier inherited them:
     * permissions on resources that the new tenant did not create, for principals whose
     * identifiers can come back.
     */
    private final RoleRepositoryAdapter roles;
    /** The tenant's resources (workflows, jobs, warehouses, connections, projects, secrets, private infrastructures). */
    private final TenantResourcePurge resources;
    /** Lots L3 and L4: retained run logs and reports. Optional: the {@code system} context can be switched off by flag. */
    private final ObjectProvider<RunRetentionManagerInputPort> runRetention;
    /**
     * ADR 0121: the SCIM configuration (token digest). A reused tenant identifier must not inherit
     * a token that is still accepted. Optional, like retention: IAM storage can be switched off by its flag.
     */
    private final ObjectProvider<ScimConfigurationRepositoryAdapter> scimConfigurations;
    /** ADR 0135: the queue and history of table maintenance. Optional, like the other {@code system} ports. */
    private final ObjectProvider<TableMaintenanceInputPort> tableMaintenances;
    /** ADR 0130: what the add-on modules keep about the tenant. */
    private final ObjectProvider<TenantDataOwner> modules;
    /** Every other row the tenant owns, last: the managers and the modules above still need theirs. */
    private final TenantRowPurge rows;

    @Override
    public Mono<Void> purge(Tenant tenant) {
        // Resources first: their deletions forget their assignments and their index one by one, and
        // still rely on the tenant's IAM rows.
        return erase(tenant, "resources", this.resources.purge(tenant))
                .then(erase(tenant, "users", this.users.deleteUsers(tenant)))
                .then(erase(tenant, "groups", this.groups.deleteGroups(tenant)))
                .then(erase(tenant, "identities", this.identities.deleteIdentities(tenant)))
                .then(erase(tenant, "identity providers", this.identityProviders.deleteIdentityProvider(tenant)))
                .then(erase(tenant, "role assignments", this.roles.deleteRoleAssignments(tenant).then()))
                .then(Mono.defer(() -> {
                    ScimConfigurationRepositoryAdapter scim = this.scimConfigurations.getIfAvailable();
                    return scim == null ? Mono.<Void>empty()
                            : erase(tenant, "configuration SCIM", scim.deleteConfiguration(tenant.getId()).then());
                }))
                .then(Mono.defer(() -> {
                    RunRetentionManagerInputPort retention = this.runRetention.getIfAvailable();
                    return retention == null ? Mono.<Void>empty()
                            : erase(tenant, "run logs and reports", retention.forgetTenant(tenant));
                }))
                .then(Mono.defer(() -> {
                    TableMaintenanceInputPort maintenances = this.tableMaintenances.getIfAvailable();
                    return maintenances == null ? Mono.<Void>empty()
                            : erase(tenant, "table maintenances", maintenances.forgetTenant(tenant.getId()));
                }))
                .thenMany(Flux.fromStream(this.modules::orderedStream))
                .concatMap(module -> erase(tenant, "data of the module class " + module.getClass().getName(),
                        Mono.defer(() -> module.forget(tenant))))
                .then(erase(tenant, "remaining rows", this.rows.purge(tenant)));
    }

    private Mono<Void> erase(Tenant tenant, String what, Mono<Void> action) {
        return action.onErrorResume(error -> {
            log.error("Tenant {}: the {} could not be erased, they remain in the database",
                    tenant.getId(), what, error);
            return Mono.empty();
        });
    }
}
