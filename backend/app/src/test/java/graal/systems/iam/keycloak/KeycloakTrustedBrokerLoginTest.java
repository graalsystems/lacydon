// SPDX-License-Identifier: Apache-2.0
package graal.systems.iam.keycloak;

import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.keycloak.admin.client.resource.AuthenticationManagementResource;
import org.keycloak.admin.client.resource.IdentityProviderResource;
import org.keycloak.admin.client.resource.IdentityProvidersResource;
import org.keycloak.admin.client.resource.RealmResource;
import org.keycloak.representations.idm.AuthenticationExecutionInfoRepresentation;
import org.keycloak.representations.idm.AuthenticationFlowRepresentation;
import org.keycloak.representations.idm.IdentityProviderMapperRepresentation;
import org.keycloak.representations.idm.IdentityProviderRepresentation;
import org.mockito.ArgumentCaptor;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * ADR 0129: automatic linking by address, without a network. Flow created and completed if missing, provider and
 * mapper set, NOTHING written when the realm is compliant, link removed from an undeclared provider — and
 * nothing deleted.
 */
class KeycloakTrustedBrokerLoginTest {

    private final RealmResource realm = mock(RealmResource.class);
    private final IdentityProvidersResource providers = mock(IdentityProvidersResource.class);
    private final AuthenticationManagementResource flows = mock(AuthenticationManagementResource.class);
    private final Map<String, IdentityProviderResource> resources = new HashMap<>();
    private final List<IdentityProviderRepresentation> live = new ArrayList<>();

    @BeforeEach
    void setUp() {
        when(this.realm.identityProviders()).thenReturn(this.providers);
        when(this.realm.flows()).thenReturn(this.flows);
        when(this.providers.findAll()).thenReturn(this.live);
        when(this.providers.get(anyString())).thenAnswer(call -> this.resources.get(call.<String>getArgument(0)));
        when(this.flows.createFlow(any())).thenReturn(Response.status(201).build());
    }

    private IdentityProviderResource idp(String alias, String providerId, String flow, boolean trust, List<IdentityProviderMapperRepresentation> mappers) {
        IdentityProviderRepresentation representation = new IdentityProviderRepresentation();
        representation.setAlias(alias);
        representation.setProviderId(providerId);
        representation.setFirstBrokerLoginFlowAlias(flow);
        representation.setTrustEmail(trust);
        this.live.add(representation);
        IdentityProviderResource resource = mock(IdentityProviderResource.class);
        when(resource.toRepresentation()).thenReturn(representation);
        when(resource.getMappers()).thenReturn(mappers);
        when(resource.addMapper(any())).thenReturn(Response.status(201).build());
        this.resources.put(alias, resource);
        return resource;
    }

    private static AuthenticationExecutionInfoRepresentation execution(int level, String provider, String flowName, String requirement) {
        AuthenticationExecutionInfoRepresentation execution = new AuthenticationExecutionInfoRepresentation();
        execution.setId(provider != null ? provider : flowName);
        execution.setLevel(level);
        execution.setProviderId(provider);
        execution.setAuthenticationFlow(flowName != null);
        execution.setDisplayName(flowName != null ? flowName : provider);
        execution.setRequirement(requirement);
        return execution;
    }

    private void conformingFlow() {
        AuthenticationFlowRepresentation flow = new AuthenticationFlowRepresentation();
        flow.setAlias(KeycloakTrustedBrokerLogin.FLOW);
        when(this.flows.getFlows()).thenReturn(List.of(flow));
        when(this.flows.getExecutions(KeycloakTrustedBrokerLogin.FLOW)).thenReturn(List.of(
                execution(0, KeycloakTrustedBrokerLogin.CREATE_IF_UNIQUE, null, "ALTERNATIVE"),
                execution(0, KeycloakTrustedBrokerLogin.AUTO_LINK, null, "ALTERNATIVE")));
    }

    private static IdentityProviderMapperRepresentation usernameMapper() {
        IdentityProviderMapperRepresentation mapper = new IdentityProviderMapperRepresentation();
        mapper.setId("m1");
        mapper.setName(KeycloakTrustedBrokerLogin.USERNAME_MAPPER);
        mapper.setIdentityProviderMapper(KeycloakTrustedBrokerLogin.USERNAME_MAPPER_TYPE);
        mapper.setConfig(new HashMap<>(KeycloakTrustedBrokerLogin.USERNAME_MAPPER_CONFIG));
        return mapper;
    }

    @Test
    @DisplayName("blank realm: flow created (create if unique, THEN automatic linking, both ALTERNATIVE), provider and mapper set")
    void aBlankRealmGetsTheFlowAndTheProvider() {
        when(this.flows.getFlows()).thenReturn(List.of());
        List<AuthenticationExecutionInfoRepresentation> created = List.of(
                execution(0, KeycloakTrustedBrokerLogin.CREATE_IF_UNIQUE, null, "DISABLED"),
                execution(0, KeycloakTrustedBrokerLogin.AUTO_LINK, null, "DISABLED"));
        when(this.flows.getExecutions(KeycloakTrustedBrokerLogin.FLOW)).thenReturn(List.of(), created);
        IdentityProviderResource sso = idp("sso", "keycloak-oidc", "first broker login", false, List.of());

        List<String> changes = KeycloakTrustedBrokerLogin.converge(this.realm, Set.of("sso"), true);

        verify(this.flows).createFlow(any());
        var order = org.mockito.Mockito.inOrder(this.flows);
        order.verify(this.flows).addExecution(KeycloakTrustedBrokerLogin.FLOW, Map.of("provider", KeycloakTrustedBrokerLogin.CREATE_IF_UNIQUE));
        order.verify(this.flows).addExecution(KeycloakTrustedBrokerLogin.FLOW, Map.of("provider", KeycloakTrustedBrokerLogin.AUTO_LINK));
        verify(this.flows, never()).addExecution(KeycloakTrustedBrokerLogin.FLOW, Map.of("provider", "idp-detect-existing-broker-user"));
        verify(this.flows, never()).addExecutionFlow(anyString(), anyMap());
        ArgumentCaptor<AuthenticationExecutionInfoRepresentation> requirements = ArgumentCaptor.forClass(AuthenticationExecutionInfoRepresentation.class);
        verify(this.flows, times(2)).updateExecutions(eq(KeycloakTrustedBrokerLogin.FLOW), requirements.capture());
        assertThat(requirements.getAllValues()).extracting(AuthenticationExecutionInfoRepresentation::getRequirement)
                .containsExactly("ALTERNATIVE", "ALTERNATIVE");

        ArgumentCaptor<IdentityProviderRepresentation> updated = ArgumentCaptor.forClass(IdentityProviderRepresentation.class);
        verify(sso).update(updated.capture());
        assertThat(updated.getValue().isTrustEmail()).isTrue();
        assertThat(updated.getValue().getFirstBrokerLoginFlowAlias()).isEqualTo(KeycloakTrustedBrokerLogin.FLOW);
        ArgumentCaptor<IdentityProviderMapperRepresentation> mapper = ArgumentCaptor.forClass(IdentityProviderMapperRepresentation.class);
        verify(sso).addMapper(mapper.capture());
        assertThat(mapper.getValue().getConfig()).containsEntry("template", "${CLAIM.email}");
        assertThat(changes).hasSize(3);
    }

    @Test
    @DisplayName("compliant: no write (neither flow, nor execution, nor provider, nor mapper), no change reported")
    void aConformingRealmIsNotWritten() {
        conformingFlow();
        IdentityProviderResource sso = idp("sso", "keycloak-oidc", KeycloakTrustedBrokerLogin.FLOW, true, List.of(usernameMapper()));
        IdentityProviderResource entra = idp("entra", "oidc", "first broker login", false, List.of());

        List<String> changes = KeycloakTrustedBrokerLogin.converge(this.realm, Set.of("sso"), true);

        assertThat(changes).isEmpty();
        verify(this.flows, never()).createFlow(any());
        verify(this.flows, never()).addExecution(anyString(), anyMap());
        verify(this.flows, never()).addExecutionFlow(anyString(), anyMap());
        verify(this.flows, never()).updateExecutions(anyString(), any());
        verify(sso, never()).update(any());
        verify(sso, never()).addMapper(any());
        verify(sso, never()).update(anyString(), any());
        verify(entra, never()).update(any());
    }

    @Test
    @DisplayName("a derived requirement (automatic linking set to DISABLED by hand) is restored")
    void aDriftedRequirementIsRestored() {
        conformingFlow();
        when(this.flows.getExecutions(KeycloakTrustedBrokerLogin.FLOW)).thenReturn(List.of(
                execution(0, KeycloakTrustedBrokerLogin.CREATE_IF_UNIQUE, null, "ALTERNATIVE"),
                execution(0, KeycloakTrustedBrokerLogin.AUTO_LINK, null, "DISABLED")));
        idp("sso", "keycloak-oidc", KeycloakTrustedBrokerLogin.FLOW, true, List.of(usernameMapper()));

        List<String> changes = KeycloakTrustedBrokerLogin.converge(this.realm, Set.of("sso"), true);

        verify(this.flows, times(1)).updateExecutions(eq(KeycloakTrustedBrokerLogin.FLOW), any());
        assertThat(changes).singleElement().asString().contains(KeycloakTrustedBrokerLogin.AUTO_LINK).contains("ALTERNATIVE");
    }

    @Test
    @DisplayName("a provider that links without being declared returns to the default flow, trustEmail false — unless the round is incomplete")
    void undeclaredLinkingIsRevoked() {
        conformingFlow();
        IdentityProviderResource former = idp("old", "keycloak-oidc", KeycloakTrustedBrokerLogin.FLOW, true, List.of());

        assertThat(KeycloakTrustedBrokerLogin.converge(this.realm, Set.of(), false)).isEmpty();
        verify(former, never()).update(any());

        List<String> changes = KeycloakTrustedBrokerLogin.converge(this.realm, Set.of(), true);

        ArgumentCaptor<IdentityProviderRepresentation> updated = ArgumentCaptor.forClass(IdentityProviderRepresentation.class);
        verify(former).update(updated.capture());
        assertThat(updated.getValue().isTrustEmail()).isFalse();
        assertThat(updated.getValue().getFirstBrokerLoginFlowAlias()).isEqualTo("first broker login");
        assertThat(changes).singleElement().asString().contains("REMOVED");
        verify(this.providers, never()).create(any());
        verify(former, never()).remove();
        verify(this.flows, never()).deleteFlow(anyString());
    }
}
