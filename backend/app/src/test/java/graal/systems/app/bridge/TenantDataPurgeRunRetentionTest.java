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
import graal.systems.iam.adapter.LocalGroupRepositoryAdapter;
import graal.systems.iam.adapter.LocalIdentityProviderRepositoryAdapter;
import graal.systems.iam.adapter.LocalIdentityRepositoryAdapter;
import graal.systems.iam.adapter.LocalUserRepositoryAdapter;
import graal.systems.iam.adapter.RoleRepositoryAdapter;
import graal.systems.iam.adapter.ScimConfigurationRepositoryAdapter;
import graal.systems.system.port.RunRetentionManagerInputPort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.ObjectProvider;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

/** Lots L3 et L4 : supprimer un locataire efface les journaux et rapports conservés de ses runs — et ses affectations de rôle. */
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
        Mockito.when(this.scim.deleteConfiguration("t-1")).thenReturn(Mono.just(true));
        Mockito.when(this.resources.purge(this.tenant)).thenReturn(Mono.empty());
        Mockito.when(this.roles.deleteRoleAssignments(this.tenant)).thenReturn(Mono.just(33L));
        Mockito.when(this.users.deleteUsers(this.tenant)).thenReturn(Mono.empty());
        Mockito.when(this.groups.deleteGroups(this.tenant)).thenReturn(Mono.empty());
        Mockito.when(this.identities.deleteIdentities(this.tenant)).thenReturn(Mono.empty());
        Mockito.when(this.providers.deleteIdentityProvider(this.tenant)).thenReturn(Mono.empty());
    }

    @SuppressWarnings("unchecked")
    private TenantDataPurge purge(RunRetentionManagerInputPort port) {
        ObjectProvider<RunRetentionManagerInputPort> provider = Mockito.mock(ObjectProvider.class);
        Mockito.when(provider.getIfAvailable()).thenReturn(port);
        ObjectProvider<ScimConfigurationRepositoryAdapter> scimProvider = Mockito.mock(ObjectProvider.class);
        Mockito.when(scimProvider.getIfAvailable()).thenReturn(this.scim);
        return new TenantDataPurge(this.users, this.groups, this.identities, this.providers, this.roles, this.resources, provider, scimProvider);
    }

    @Test
    @DisplayName("ADR 0121 : la configuration SCIM part avec le locataire — un identifiant réutilisé n'hérite d'aucun jeton accepté")
    void forgetsTheScimConfiguration() {
        StepVerifier.create(purge(null).purge(this.tenant)).verifyComplete();

        Mockito.verify(this.scim).deleteConfiguration("t-1");
    }

    @Test
    @DisplayName("le locataire supprimé : ses journaux et rapports conservés partent avec ses lignes IAM")
    void forgetsTheRetainedRuns() {
        Mockito.when(this.retention.forgetTenant(this.tenant)).thenReturn(Mono.empty());

        StepVerifier.create(purge(this.retention).purge(this.tenant)).verifyComplete();

        Mockito.verify(this.retention).forgetTenant(this.tenant);
    }

    @Test
    @DisplayName("le locataire supprimé : ses affectations de rôle partent aussi (33 orphelines mesurées en prod le 2026-11-03)")
    void forgetsTheRoleAssignments() {
        StepVerifier.create(purge(null).purge(this.tenant)).verifyComplete();

        Mockito.verify(this.roles).deleteRoleAssignments(this.tenant);
    }

    @Test
    @DisplayName("les ressources du locataire partent d'abord, puis ses lignes IAM ; un échec des ressources n'arrête pas la purge")
    void resourcesFirstAndIsolated() {
        java.util.List<String> subscribed = new java.util.ArrayList<>();
        Mockito.when(this.resources.purge(this.tenant)).thenReturn(Mono.defer(() -> {
            subscribed.add("ressources");
            return Mono.error(new IllegalStateException("cluster injoignable"));
        }));
        Mockito.when(this.users.deleteUsers(this.tenant)).thenReturn(Mono.fromRunnable(() -> subscribed.add("utilisateurs")));
        Mockito.when(this.roles.deleteRoleAssignments(this.tenant)).thenReturn(Mono.fromCallable(() -> {
            subscribed.add("affectations");
            return 1L;
        }));

        StepVerifier.create(purge(null).purge(this.tenant)).verifyComplete();

        org.assertj.core.api.Assertions.assertThat(subscribed).containsExactly("ressources", "utilisateurs", "affectations");
    }

    @Test
    @DisplayName("un échec de l'effacement des affectations n'empêche ni le reste de la purge ni la suppression du locataire")
    void aRoleAssignmentFailureDoesNotStopThePurge() {
        Mockito.when(this.roles.deleteRoleAssignments(this.tenant)).thenReturn(Mono.error(new IllegalStateException("base indisponible")));
        Mockito.when(this.retention.forgetTenant(this.tenant)).thenReturn(Mono.empty());

        StepVerifier.create(purge(this.retention).purge(this.tenant)).verifyComplete();

        Mockito.verify(this.retention).forgetTenant(this.tenant);
    }

    @Test
    @DisplayName("un échec de l'effacement des journaux n'empêche pas la suppression du locataire")
    void aFailureDoesNotStopTheTenantDeletion() {
        Mockito.when(this.retention.forgetTenant(this.tenant)).thenReturn(Mono.error(new IllegalStateException("base indisponible")));

        StepVerifier.create(purge(this.retention).purge(this.tenant)).verifyComplete();
    }

    @Test
    @DisplayName("contexte system coupé (pas de port) : la purge IAM aboutit quand même")
    void withoutThePortItStillCompletes() {
        StepVerifier.create(purge(null).purge(this.tenant)).verifyComplete();

        Mockito.verify(this.users).deleteUsers(this.tenant);
    }
}
