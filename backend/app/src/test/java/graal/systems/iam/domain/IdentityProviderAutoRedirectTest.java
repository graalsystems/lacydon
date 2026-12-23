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
 * ADR 0128 (2026-12-17): {@code metadata.auto_redirect} of an identity provider — sign-in to the tenant's
 * realm redirects straight to it (company SSO, without the realm's form). Set in the realm BEFORE
 * the database write, removed when it is turned off or the provider is deleted, only one per tenant, never
 * on an LDAP federation, and without rewriting the provider in Keycloak when only this setting changes.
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
    @DisplayName("creation with auto_redirect: the provider, THEN the forced redirect to its id, THEN the database")
    void creationSetsTheRedirectBeforeTheDatabase() {
        IdentityProvider created = this.manager.createIdentityProvider(this.tenant, sso(null, true)).block();

        var order = inOrder(this.keycloak, this.local);
        order.verify(this.keycloak).createIdentityProvider(any(), any());
        order.verify(this.keycloak).redirectByDefault(this.tenant, created.getId());
        order.verify(this.local).createIdentityProvider(any(), any());
    }

    @Test
    @DisplayName("creation without auto_redirect (or false): the realm keeps its form, no call to the flow")
    void creationWithoutTheFlagLeavesTheFlowAlone() {
        this.manager.createIdentityProvider(this.tenant, sso(null, null)).block();
        this.manager.createIdentityProvider(this.tenant, sso(null, "false")).block();
        verify(this.keycloak, never()).redirectByDefault(any(), any());
    }

    @Test
    @DisplayName("only one per tenant: a second provider with auto_redirect is refused with an explicit 400, nothing is created")
    void onlyOneProviderRedirects() {
        doReturn(Flux.just(sso("already-there", true))).when(this.local).findIdentityProviders(any());
        StepVerifier.create(this.manager.createIdentityProvider(this.tenant, sso(null, true)))
                .expectErrorMatches(e -> e.getMessage().contains("IDENTITY_PROVIDER_INVALID") && e.getMessage().contains("already-there"))
                .verify();
        verify(this.keycloak, never()).createIdentityProvider(any(), any());
        verify(this.keycloak, never()).redirectByDefault(any(), any());
    }

    @Test
    @DisplayName("the database write fails: the forced redirect is removed, then the provider")
    void aFailedDatabaseWriteUndoesTheRedirect() {
        doReturn(Mono.error(new IllegalStateException("base unavailable"))).when(this.local).createIdentityProvider(any(), any());
        StepVerifier.create(this.manager.createIdentityProvider(this.tenant, sso(null, true))).expectErrorMessage("base unavailable").verify();
        var order = inOrder(this.keycloak);
        order.verify(this.keycloak).redirectByDefault(eq(this.tenant), anyString());
        order.verify(this.keycloak).redirectByDefault(eq(this.tenant), isNull());
        order.verify(this.keycloak).deleteIdentityProvider(any(), any());
    }

    @Test
    @DisplayName("PATCH auto_redirect true: redirect set, the provider is NOT rewritten in Keycloak; false: redirect removed")
    void patchingTheFlagOnlyTouchesTheFlow() {
        StepVerifier.create(this.manager.updateIdentityProvider(this.tenant, sso("idp-1", null), sso("idp-1", true))).expectNextCount(1).verifyComplete();
        verify(this.keycloak).redirectByDefault(this.tenant, "idp-1");
        StepVerifier.create(this.manager.updateIdentityProvider(this.tenant, sso("idp-1", true), sso("idp-1", false))).expectNextCount(1).verifyComplete();
        verify(this.keycloak).redirectByDefault(this.tenant, null);
        verify(this.keycloak, never()).updateIdentityProvider(any(), any());
    }

    @Test
    @DisplayName("PATCH: the provider itself can keep its setting (it does not block itself), another one is refused")
    void patchUniquenessIgnoresItself() {
        doReturn(Flux.just(sso("idp-1", false), sso("other", true))).when(this.local).findIdentityProviders(any());
        StepVerifier.create(this.manager.updateIdentityProvider(this.tenant, sso("idp-1", null), sso("idp-1", true)))
                .expectErrorMatches(e -> e.getMessage().contains("other")).verify();
        verify(this.local, never()).updateIdentityProvider(any(), any());
    }

    @Test
    @DisplayName("the realm refuses the redirect: nothing is written to the database")
    void aRealmFailureWritesNothing() {
        doReturn(Mono.error(
                graal.systems.iam.StandardErrorCodes.IDENTITY_PROVIDER_UPDATE_FAILED.wrapAsException("idp-1")))
                .when(this.keycloak).redirectByDefault(any(), any());
        StepVerifier.create(this.manager.updateIdentityProvider(this.tenant, sso("idp-1", null), sso("idp-1", true)))
                .expectErrorMatches(e -> e.getMessage().contains("IDENTITY_PROVIDER_UPDATE_FAILED")).verify();
        verify(this.local, never()).updateIdentityProvider(any(), any());
    }

    @Test
    @DisplayName("deletion of the provider that forces the redirect: the redirect is removed before it")
    void deletionClearsTheRedirect() {
        when(this.local.findIdentityProviderById(any(), eq("idp-1"))).thenReturn(Mono.just(sso("idp-1", true)));
        this.manager.deleteIdentityProviderById(this.tenant, "idp-1").block();
        var order = inOrder(this.keycloak);
        order.verify(this.keycloak).redirectByDefault(this.tenant, null);
        order.verify(this.keycloak).deleteIdentityProvider(any(), any());
    }

    @Test
    @DisplayName("shape: auto_redirect is true or false; an LDAP federation has none (unknown key)")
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
