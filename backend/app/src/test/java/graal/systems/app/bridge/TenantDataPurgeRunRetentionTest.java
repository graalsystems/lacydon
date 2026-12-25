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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.ObjectProvider;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

/** Lots L3 and L4: deleting a tenant erases the retained logs and reports of its runs — and its role assignments. */
class TenantDataPurgeRunRetentionTest {

    private final Tenant tenant = new Tenant();
    private LocalUserRepositoryAdapter users;
    private LocalGroupRepositoryAdapter groups;
    private LocalIdentityRepositoryAdapter identities;
    private LocalIdentityProviderRepositoryAdapter providers;
    private RoleRepositoryAdapter roles;
    private TenantResourcePurge resources;
    private RunRetentionManagerInputPort retention;
    private ScimConfigurationRepositoryAdapter scim;
    private TableMaintenanceInputPort maintenances;
    private TenantRowPurge rows;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        this.tenant.setId("t-1");
        this.users = Mockito.mock(LocalUserRepositoryAdapter.class);
        this.groups = Mockito.mock(LocalGroupRepositoryAdapter.class);
        this.identities = Mockito.mock(LocalIdentityRepositoryAdapter.class);
        this.providers = Mockito.mock(LocalIdentityProviderRepositoryAdapter.class);
        this.retention = Mockito.mock(RunRetentionManagerInputPort.class);
        this.roles = Mockito.mock(RoleRepositoryAdapter.class);
        this.resources = Mockito.mock(TenantResourcePurge.class);
        this.scim = Mockito.mock(ScimConfigurationRepositoryAdapter.class);
        this.rows = Mockito.mock(TenantRowPurge.class);
        Mockito.when(this.rows.purge(this.tenant)).thenReturn(Mono.empty());
        Mockito.when(this.scim.deleteConfiguration("t-1")).thenReturn(Mono.just(true));
        this.maintenances = Mockito.mock(TableMaintenanceInputPort.class);
        Mockito.when(this.maintenances.forgetTenant("t-1")).thenReturn(Mono.empty());
        Mockito.when(this.resources.purge(this.tenant)).thenReturn(Mono.empty());
        Mockito.when(this.roles.deleteRoleAssignments(this.tenant)).thenReturn(Mono.just(33L));
        Mockito.when(this.users.deleteUsers(this.tenant)).thenReturn(Mono.empty());
        Mockito.when(this.groups.deleteGroups(this.tenant)).thenReturn(Mono.empty());
        Mockito.when(this.identities.deleteIdentities(this.tenant)).thenReturn(Mono.empty());
        Mockito.when(this.providers.deleteIdentityProvider(this.tenant)).thenReturn(Mono.empty());
    }

    @SuppressWarnings("unchecked")
    private TenantDataPurge purge(RunRetentionManagerInputPort port, TenantDataOwner... modules) {
        ObjectProvider<RunRetentionManagerInputPort> provider = Mockito.mock(ObjectProvider.class);
        Mockito.when(provider.getIfAvailable()).thenReturn(port);
        ObjectProvider<ScimConfigurationRepositoryAdapter> scimProvider = Mockito.mock(ObjectProvider.class);
        Mockito.when(scimProvider.getIfAvailable()).thenReturn(this.scim);
        ObjectProvider<TableMaintenanceInputPort> maintenanceProvider = Mockito.mock(ObjectProvider.class);
        Mockito.when(maintenanceProvider.getIfAvailable()).thenReturn(this.maintenances);
        ObjectProvider<TenantDataOwner> moduleProvider = Mockito.mock(ObjectProvider.class);
        Mockito.when(moduleProvider.orderedStream()).thenAnswer(call -> java.util.stream.Stream.of(modules));
        return new TenantDataPurge(this.users, this.groups, this.identities, this.providers, this.roles, this.resources, provider,
                scimProvider, maintenanceProvider, moduleProvider, this.rows);
    }

    @Test
    @DisplayName("ADR 0121: the SCIM configuration goes away with the tenant — a reused identifier inherits no accepted token")
    void forgetsTheScimConfiguration() {
        StepVerifier.create(purge(null).purge(this.tenant)).verifyComplete();

        Mockito.verify(this.scim).deleteConfiguration("t-1");
    }

    @Test
    @DisplayName("ADR 0135: the maintenance queue and history go away with the tenant")
    void forgetsTheTableMaintenances() {
        StepVerifier.create(purge(null).purge(this.tenant)).verifyComplete();

        Mockito.verify(this.maintenances).forgetTenant("t-1");
    }

    @Test
    @DisplayName("the deleted tenant: its retained logs and reports go away with its IAM rows")
    void forgetsTheRetainedRuns() {
        Mockito.when(this.retention.forgetTenant(this.tenant)).thenReturn(Mono.empty());

        StepVerifier.create(purge(this.retention).purge(this.tenant)).verifyComplete();

        Mockito.verify(this.retention).forgetTenant(this.tenant);
    }

    @Test
    @DisplayName("ADR 0130: every add-on module forgets the tenant, last; one that fails, even at once, stops neither the others nor the deletion")
    void addOnModulesForgetTheTenant() {
        java.util.List<String> forgotten = new java.util.ArrayList<>();
        Mockito.when(this.retention.forgetTenant(this.tenant)).thenReturn(Mono.fromRunnable(() -> forgotten.add("platform")));

        StepVerifier.create(purge(this.retention,
                t -> Mono.error(new IllegalStateException("base unavailable")),
                t -> {
                    throw new IllegalStateException("bug");
                },
                t -> Mono.fromRunnable(() -> forgotten.add("module of " + t.getId()))).purge(this.tenant)).verifyComplete();

        org.assertj.core.api.Assertions.assertThat(forgotten).containsExactly("platform", "module of t-1");
    }

    @Test
    @DisplayName("the deleted tenant: its role assignments go away too (33 orphans measured in prod on 2026-11-03)")
    void forgetsTheRoleAssignments() {
        StepVerifier.create(purge(null).purge(this.tenant)).verifyComplete();

        Mockito.verify(this.roles).deleteRoleAssignments(this.tenant);
    }

    @Test
    @DisplayName("the tenant's resources go first, then its IAM rows; a failure on the resources does not stop the purge")
    void resourcesFirstAndIsolated() {
        java.util.List<String> subscribed = new java.util.ArrayList<>();
        Mockito.when(this.resources.purge(this.tenant)).thenReturn(Mono.defer(() -> {
            subscribed.add("resources");
            return Mono.error(new IllegalStateException("cluster unreachable"));
        }));
        Mockito.when(this.users.deleteUsers(this.tenant)).thenReturn(Mono.fromRunnable(() -> subscribed.add("users")));
        Mockito.when(this.roles.deleteRoleAssignments(this.tenant)).thenReturn(Mono.fromCallable(() -> {
            subscribed.add("assignments");
            return 1L;
        }));

        StepVerifier.create(purge(null).purge(this.tenant)).verifyComplete();

        org.assertj.core.api.Assertions.assertThat(subscribed).containsExactly("resources", "users", "assignments");
    }

    @Test
    @DisplayName("a failure to erase the assignments prevents neither the rest of the purge nor the deletion of the tenant")
    void aRoleAssignmentFailureDoesNotStopThePurge() {
        Mockito.when(this.roles.deleteRoleAssignments(this.tenant)).thenReturn(Mono.error(new IllegalStateException("base unavailable")));
        Mockito.when(this.retention.forgetTenant(this.tenant)).thenReturn(Mono.empty());

        StepVerifier.create(purge(this.retention).purge(this.tenant)).verifyComplete();

        Mockito.verify(this.retention).forgetTenant(this.tenant);
    }

    @Test
    @DisplayName("a failure to erase the logs does not prevent the deletion of the tenant")
    void aFailureDoesNotStopTheTenantDeletion() {
        Mockito.when(this.retention.forgetTenant(this.tenant)).thenReturn(Mono.error(new IllegalStateException("base unavailable")));

        StepVerifier.create(purge(this.retention).purge(this.tenant)).verifyComplete();
    }

    @Test
    @DisplayName("system context disabled (no port): the IAM purge still completes")
    void withoutThePortItStillCompletes() {
        StepVerifier.create(purge(null).purge(this.tenant)).verifyComplete();

        Mockito.verify(this.users).deleteUsers(this.tenant);
    }
}
