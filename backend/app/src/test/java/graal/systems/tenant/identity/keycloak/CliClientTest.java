package graal.systems.tenant.identity.keycloak;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.jdbc.cluster.LeaderElection;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.keycloak.admin.client.Keycloak;
import org.keycloak.admin.client.resource.ClientResource;
import org.keycloak.admin.client.resource.ClientsResource;
import org.keycloak.admin.client.resource.RealmResource;
import org.keycloak.admin.client.resource.RealmsResource;
import org.keycloak.representations.idm.ClientRepresentation;
import org.keycloak.representations.idm.RealmRepresentation;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.beans.factory.ObjectProvider;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;

/** Lot KG2b : le client public {@code graal-cli} — device flow seul, créé ou remis d'aplomb, idempotent, leader seulement. */
class CliClientTest {

    @Test
    @DisplayName("représentation : public, device flow seul — ni code d'autorisation, ni ROPC, ni implicite, ni compte de service, ni redirection")
    void deviceFlowOnly() {
        ClientRepresentation client = CliClient.representation("graal-cli");
        assertThat(client.getClientId()).isEqualTo("graal-cli");
        assertThat(client.isPublicClient()).isTrue();
        assertThat(client.isStandardFlowEnabled()).isFalse();
        assertThat(client.isImplicitFlowEnabled()).isFalse();
        assertThat(client.isDirectAccessGrantsEnabled()).isFalse();
        assertThat(client.isServiceAccountsEnabled()).isFalse();
        assertThat(client.isConsentRequired()).isTrue();
        assertThat(client.getAttributes()).containsEntry("oauth2.device.code.lifespan", "300").containsEntry("client.session.max.lifespan", "28800");
        assertThat(client.getRedirectUris()).isEmpty();
        assertThat(client.getWebOrigins()).isEmpty();
        assertThat(client.getAttributes()).containsEntry("oauth2.device.authorization.grant.enabled", "true")
                .containsEntry("oidc.ciba.grant.enabled", "false");
        assertThat(client.getDefaultClientScopes()).contains("profile", "basic");
        assertThat(CliClient.drift(client)).isEmpty();
    }

    private static RealmResource realm(List<ClientRepresentation> existing, ClientResource resource, ClientsResource clients) {
        RealmResource realm = Mockito.mock(RealmResource.class);
        Mockito.when(realm.clients()).thenReturn(clients);
        Mockito.when(clients.findByClientId("graal-cli")).thenReturn(existing);
        Mockito.when(clients.get(any())).thenReturn(resource);
        Mockito.when(clients.create(any())).thenReturn(Response.status(201).build());
        return realm;
    }

    @Test
    @DisplayName("ensure : absent → créé ; conforme → rien ; dérivé (code d'autorisation, ROPC ouverts à la main) → refermé")
    void ensure() {
        ClientsResource clients = Mockito.mock(ClientsResource.class);
        ClientResource resource = Mockito.mock(ClientResource.class);
        RealmResource empty = realm(List.of(), resource, clients);
        assertThat(CliClient.ensure(empty, "graal-cli")).hasSize(1);
        ArgumentCaptor<ClientRepresentation> created = ArgumentCaptor.forClass(ClientRepresentation.class);
        Mockito.verify(clients).create(created.capture());
        assertThat(CliClient.drift(created.getValue())).isEmpty();

        ClientRepresentation conform = CliClient.representation("graal-cli");
        conform.setId("id-1");
        ClientsResource clients2 = Mockito.mock(ClientsResource.class);
        RealmResource ok = realm(List.of(conform), resource, clients2);
        assertThat(CliClient.ensure(ok, "graal-cli")).isEmpty();
        Mockito.verify(clients2, Mockito.never()).create(any());
        Mockito.verify(resource, Mockito.never()).update(any());

        ClientRepresentation drifted = CliClient.representation("graal-cli");
        drifted.setId("id-2");
        drifted.setStandardFlowEnabled(true);
        drifted.setDirectAccessGrantsEnabled(true);
        drifted.setConsentRequired(false);
        drifted.setRedirectUris(List.of("https://evil.example/*"));
        Map<String, String> attributes = new HashMap<>(drifted.getAttributes());
        attributes.put("oauth2.device.authorization.grant.enabled", "false");
        drifted.setAttributes(attributes);
        ClientsResource clients3 = Mockito.mock(ClientsResource.class);
        RealmResource bad = realm(List.of(drifted), resource, clients3);
        assertThat(CliClient.ensure(bad, "graal-cli").get(0)).contains("standardFlowEnabled", "directAccessGrantsEnabled", "consentRequired");
        ArgumentCaptor<ClientRepresentation> updated = ArgumentCaptor.forClass(ClientRepresentation.class);
        Mockito.verify(resource).update(updated.capture());
        assertThat(CliClient.drift(updated.getValue())).isEmpty();
        assertThat(updated.getValue().isStandardFlowEnabled()).isFalse();
    }

    @Test
    @DisplayName("réconciliation : leader seulement, ni master ni admin, un realm en défaut n'arrête pas les suivants")
    @SuppressWarnings("unchecked")
    void sync() {
        Keycloak keycloak = Mockito.mock(Keycloak.class);
        RealmsResource realms = Mockito.mock(RealmsResource.class);
        Mockito.when(keycloak.realms()).thenReturn(realms);
        List<RealmRepresentation> all = new java.util.ArrayList<>();
        for (String name : List.of("master", "admin", "acme-broken", "acme")) {
            RealmRepresentation r = new RealmRepresentation();
            r.setRealm(name);
            all.add(r);
        }
        Mockito.when(realms.findAll()).thenReturn(all);
        RealmResource broken = Mockito.mock(RealmResource.class);
        Mockito.when(broken.clients()).thenThrow(new IllegalStateException("panne"));
        ClientsResource clients = Mockito.mock(ClientsResource.class);
        RealmResource acme = realm(List.of(), Mockito.mock(ClientResource.class), clients);
        Mockito.when(keycloak.realm("acme-broken")).thenReturn(broken);
        Mockito.when(keycloak.realm("acme")).thenReturn(acme);
        ObjectProvider<Keycloak> provider = Mockito.mock(ObjectProvider.class);
        ObjectProvider<LeaderElection> leaders = Mockito.mock(ObjectProvider.class);
        Mockito.when(leaders.getIfAvailable(any(java.util.function.Supplier.class))).thenReturn(LeaderElection.ALWAYS);
        CliClientSync sync = new CliClientSync(provider, leaders, true, Duration.ofMinutes(10), "graal-cli");
        assertThat(sync.syncOnce(keycloak)).containsExactly("acme : client graal-cli créé (device flow seul)");
        Mockito.verify(keycloak, Mockito.never()).realm("master");
        Mockito.verify(keycloak, Mockito.never()).realm("admin");

        ObjectProvider<LeaderElection> follower = Mockito.mock(ObjectProvider.class);
        Mockito.when(follower.getIfAvailable(any(java.util.function.Supplier.class))).thenReturn(Mockito.mock(LeaderElection.class));
        assertThat(new CliClientSync(provider, follower, true, Duration.ofMinutes(10), "graal-cli").syncOnce(keycloak)).isEmpty();
    }
}
