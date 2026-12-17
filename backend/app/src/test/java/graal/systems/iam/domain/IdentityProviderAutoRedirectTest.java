// SPDX-License-Identifier: Apache-2.0
package graal.systems.iam.domain;

import graal.systems.core.Metadata;
import graal.systems.core.Tenant;
import graal.systems.core.date.DefaultInstantFactory;
import graal.systems.iam.IdentityProvider;
import graal.systems.iam.IdentityProviderTypes;
import graal.systems.iam.adapter.LocalIdentityProviderRepositoryAdapter;
import graal.systems.iam.adapter.RemoteIdentityProviderRegistryAdapter;
import graal.systems.security.rbac.RbacService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * ADR 0128 (2026-12-17) : {@code metadata.auto_redirect} d'un fournisseur d'identité — la connexion au realm du
 * locataire renvoie d'office vers lui (SSO de l'entreprise, sans le formulaire du realm). Posé dans le realm AVANT
 * l'écriture en base, retiré quand il est coupé ou que le fournisseur est supprimé, un seul par locataire, jamais
 * sur une fédération LDAP, et sans réécrire le fournisseur chez Keycloak quand seul ce réglage change.
 */
class IdentityProviderAutoRedirectTest {

    private final LocalIdentityProviderRepositoryAdapter local = mock(LocalIdentityProviderRepositoryAdapter.class);
    private final RemoteIdentityProviderRegistryAdapter keycloak = mock(RemoteIdentityProviderRegistryAdapter.class);
    private final RbacService rbac = mock(RbacService.class);
    private final IdentityProviderManager manager = new IdentityProviderManager(new DefaultInstantFactory(), this.local, this.keycloak, this.rbac);
    private final Tenant tenant = new Tenant();

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        this.tenant.setId("diametral");
        when(this.rbac.doIfPermission(any(Tenant.class), anyString(), anyString(), anyString(), any(Mono.class)))
                .thenAnswer(call -> call.getArgument(4));
        when(this.local.updateIdentityProvider(any(), any())).thenAnswer(call -> Mono.just(call.getArgument(1)));
        when(this.local.createIdentityProvider(any(), any())).thenAnswer(call -> Mono.just(call.getArgument(1)));
        when(this.local.deleteIdentityProviderById(any(), any())).thenReturn(Mono.empty());
        when(this.local.findIdentityProviders(any())).thenReturn(Flux.empty());
        when(this.keycloak.createIdentityProvider(any(), any())).thenAnswer(call -> Mono.just(call.getArgument(1)));
        when(this.keycloak.updateIdentityProvider(any(), any())).thenReturn(Mono.empty());
        when(this.keycloak.deleteIdentityProvider(any(), any())).thenReturn(Mono.empty());
        when(this.keycloak.redirectByDefault(any(), any())).thenReturn(Mono.empty());
    }

    private static IdentityProvider sso(String id, Object autoRedirect) {
        IdentityProvider idp = new IdentityProvider();
        idp.setId(id);
        idp.setType("keycloak-oidc");
        idp.setName("SSO Diametral");
        idp.setClientId("graal-data");
        idp.setClientSecret("s");
        Metadata metadata = new Metadata();
        metadata.set("discovery_url", "https://sso.shared.diametral.com/realms/platform/.well-known/openid-configuration");
        if (autoRedirect != null) {
            metadata.set(IdentityProviderTypes.AUTO_REDIRECT, autoRedirect);
        }
        idp.setMetadata(metadata);
        return idp;
    }

    @Test
    @DisplayName("création avec auto_redirect : le fournisseur, PUIS le renvoi d'office vers son id, PUIS la base")
    void creationSetsTheRedirectBeforeTheDatabase() {
        IdentityProvider created = this.manager.createIdentityProvider(this.tenant, sso(null, true)).block();

        var order = inOrder(this.keycloak, this.local);
        order.verify(this.keycloak).createIdentityProvider(any(), any());
        order.verify(this.keycloak).redirectByDefault(this.tenant, created.getId());
        order.verify(this.local).createIdentityProvider(any(), any());
    }

    @Test
    @DisplayName("création sans auto_redirect (ou à false) : le realm garde son formulaire, aucun appel au flux")
    void creationWithoutTheFlagLeavesTheFlowAlone() {
        this.manager.createIdentityProvider(this.tenant, sso(null, null)).block();
        this.manager.createIdentityProvider(this.tenant, sso(null, "false")).block();
        verify(this.keycloak, never()).redirectByDefault(any(), any());
    }

    @Test
    @DisplayName("un seul par locataire : un second fournisseur à auto_redirect est refusé en 400 nommé, rien n'est créé")
    void onlyOneProviderRedirects() {
        doReturn(Flux.just(sso("deja-la", true))).when(this.local).findIdentityProviders(any());
        StepVerifier.create(this.manager.createIdentityProvider(this.tenant, sso(null, true)))
                .expectErrorMatches(e -> e.getMessage().contains("IDENTITY_PROVIDER_INVALID") && e.getMessage().contains("deja-la"))
                .verify();
        verify(this.keycloak, never()).createIdentityProvider(any(), any());
        verify(this.keycloak, never()).redirectByDefault(any(), any());
    }

    @Test
    @DisplayName("l'écriture en base échoue : le renvoi d'office est retiré, puis le fournisseur")
    void aFailedDatabaseWriteUndoesTheRedirect() {
        doReturn(Mono.error(new IllegalStateException("base indisponible"))).when(this.local).createIdentityProvider(any(), any());
        StepVerifier.create(this.manager.createIdentityProvider(this.tenant, sso(null, true))).expectErrorMessage("base indisponible").verify();
        var order = inOrder(this.keycloak);
        order.verify(this.keycloak).redirectByDefault(eq(this.tenant), anyString());
        order.verify(this.keycloak).redirectByDefault(eq(this.tenant), isNull());
        order.verify(this.keycloak).deleteIdentityProvider(any(), any());
    }

    @Test
    @DisplayName("PATCH auto_redirect true : renvoi posé, le fournisseur n'est PAS réécrit chez Keycloak ; false : renvoi retiré")
    void patchingTheFlagOnlyTouchesTheFlow() {
        StepVerifier.create(this.manager.updateIdentityProvider(this.tenant, sso("idp-1", null), sso("idp-1", true))).expectNextCount(1).verifyComplete();
        verify(this.keycloak).redirectByDefault(this.tenant, "idp-1");
        StepVerifier.create(this.manager.updateIdentityProvider(this.tenant, sso("idp-1", true), sso("idp-1", false))).expectNextCount(1).verifyComplete();
        verify(this.keycloak).redirectByDefault(this.tenant, null);
        verify(this.keycloak, never()).updateIdentityProvider(any(), any());
    }

    @Test
    @DisplayName("PATCH : le fournisseur lui-même peut garder son réglage (il ne se bloque pas), un autre est refusé")
    void patchUniquenessIgnoresItself() {
        doReturn(Flux.just(sso("idp-1", false), sso("autre", true))).when(this.local).findIdentityProviders(any());
        StepVerifier.create(this.manager.updateIdentityProvider(this.tenant, sso("idp-1", null), sso("idp-1", true)))
                .expectErrorMatches(e -> e.getMessage().contains("autre")).verify();
        verify(this.local, never()).updateIdentityProvider(any(), any());
    }

    @Test
    @DisplayName("le realm refuse le renvoi : rien n'est écrit en base")
    void aRealmFailureWritesNothing() {
        doReturn(Mono.error(
                graal.systems.iam.StandardErrorCodes.IDENTITY_PROVIDER_UPDATE_FAILED.wrapAsException("idp-1")))
                .when(this.keycloak).redirectByDefault(any(), any());
        StepVerifier.create(this.manager.updateIdentityProvider(this.tenant, sso("idp-1", null), sso("idp-1", true)))
                .expectErrorMatches(e -> e.getMessage().contains("IDENTITY_PROVIDER_UPDATE_FAILED")).verify();
        verify(this.local, never()).updateIdentityProvider(any(), any());
    }

    @Test
    @DisplayName("suppression du fournisseur qui renvoie d'office : le renvoi est retiré avant lui")
    void deletionClearsTheRedirect() {
        when(this.local.findIdentityProviderById(any(), eq("idp-1"))).thenReturn(Mono.just(sso("idp-1", true)));
        this.manager.deleteIdentityProviderById(this.tenant, "idp-1").block();
        var order = inOrder(this.keycloak);
        order.verify(this.keycloak).redirectByDefault(this.tenant, null);
        order.verify(this.keycloak).deleteIdentityProvider(any(), any());
    }

    @Test
    @DisplayName("forme : auto_redirect vaut true ou false ; une fédération LDAP n'en a pas (clé inconnue)")
    void shape() {
        IdentityProvider odd = sso("x", "oui");
        assertThat(IdentityProviderTypes.problem(odd)).hasValueSatisfying(p -> assertThat(p).contains("auto_redirect must be true or false"));
        assertThat(IdentityProviderTypes.problem(sso("x", true))).isEmpty();
        assertThat(IdentityProviderTypes.autoRedirect(sso("x", "TRUE"))).isTrue();
        assertThat(IdentityProviderTypes.autoRedirect(sso("x", null))).isFalse();

        IdentityProvider ldap = new IdentityProvider();
        ldap.setType("ldap");
        Metadata metadata = new Metadata();
        metadata.set("connection_url", "ldaps://ad.example");
        metadata.set("users_dn", "ou=people,dc=example");
        metadata.set(IdentityProviderTypes.AUTO_REDIRECT, true);
        ldap.setMetadata(metadata);
        assertThat(IdentityProviderTypes.problem(ldap)).hasValueSatisfying(p -> assertThat(p).contains("unknown metadata key auto_redirect"));
    }
}
