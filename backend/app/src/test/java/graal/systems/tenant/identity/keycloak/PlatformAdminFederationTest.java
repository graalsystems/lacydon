package graal.systems.tenant.identity.keycloak;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.SharedConstants;
import jakarta.ws.rs.NotFoundException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.keycloak.admin.client.Keycloak;
import org.keycloak.admin.client.resource.IdentityProviderResource;
import org.keycloak.admin.client.resource.IdentityProvidersResource;
import org.keycloak.admin.client.resource.RealmResource;
import org.keycloak.admin.client.resource.RealmsResource;
import org.keycloak.admin.client.resource.RolesResource;
import org.keycloak.representations.idm.IdentityProviderMapperRepresentation;
import org.keycloak.representations.idm.IdentityProviderRepresentation;
import org.keycloak.representations.idm.RealmRepresentation;
import org.keycloak.representations.idm.RoleRepresentation;
import org.springframework.beans.factory.ObjectProvider;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class PlatformAdminFederationTest {

    /** Un realm Keycloak en memoire : roles et mappeurs de l'IdP {@code admin}. */
    private static final class FakeRealm {
        final List<RoleRepresentation> roles = new ArrayList<>();
        final List<IdentityProviderMapperRepresentation> mappers = new ArrayList<>();
        /** Ce qu'un IdP pose avant le 2026-11-03 rendait : ni URL ni clientId, le secret masque. */
        final Map<String, String> config = new java.util.HashMap<>(Map.of(
                "syncMode", "IMPORT", "clientSecret", "**********", "useJwksUrl", "true"));
        final List<IdentityProviderRepresentation> updates = new ArrayList<>();
        final RealmResource resource = mock(RealmResource.class);

        FakeRealm(boolean withIdp) {
            RolesResource rolesResource = mock(RolesResource.class);
            when(rolesResource.list()).thenAnswer(i -> new ArrayList<>(roles));
            org.mockito.Mockito.doAnswer(i -> {
                roles.add(i.getArgument(0));
                return null;
            }).when(rolesResource).create(any(RoleRepresentation.class));
            when(resource.roles()).thenReturn(rolesResource);

            IdentityProviderResource idp = mock(IdentityProviderResource.class);
            if (withIdp) {
                when(idp.toRepresentation()).thenAnswer(i -> {
                    IdentityProviderRepresentation rep = new IdentityProviderRepresentation();
                    rep.setConfig(new java.util.HashMap<>(config));
                    return rep;
                });
                org.mockito.Mockito.doAnswer(i -> {
                    IdentityProviderRepresentation rep = i.getArgument(0);
                    config.clear();
                    config.putAll(rep.getConfig());
                    updates.add(rep);
                    return null;
                }).when(idp).update(any(IdentityProviderRepresentation.class));
            } else {
                when(idp.toRepresentation()).thenThrow(new NotFoundException());
            }
            when(idp.getMappers()).thenAnswer(i -> new ArrayList<>(mappers));
            org.mockito.Mockito.doAnswer(i -> {
                mappers.add(i.getArgument(0));
                return null;
            }).when(idp).addMapper(any(IdentityProviderMapperRepresentation.class));
            IdentityProvidersResource idps = mock(IdentityProvidersResource.class);
            when(idps.get(SharedConstants.ADMIN_IDP_ALIAS)).thenReturn(idp);
            when(resource.identityProviders()).thenReturn(idps);
        }
    }

    @Test
    @DisplayName("ensure pose le role et le mappeur FORCE, puis ne change plus rien (idempotent)")
    void ensureIsIdempotent() {
        FakeRealm realm = new FakeRealm(true);
        assertThat(PlatformAdminFederation.ensure(realm.resource)).hasSize(2);
        assertThat(realm.roles).extracting(RoleRepresentation::getName).containsExactly(SharedConstants.ADMIN_IDP_ROLE);
        assertThat(realm.mappers).singleElement().satisfies(m -> {
            assertThat(m.getIdentityProviderMapper()).isEqualTo("oidc-hardcoded-role-idp-mapper");
            assertThat(m.getConfig()).containsEntry("role", SharedConstants.ADMIN_IDP_ROLE).containsEntry("syncMode", "FORCE");
        });
        assertThat(PlatformAdminFederation.ensure(realm.resource)).isEmpty();
        assertThat(realm.roles).hasSize(1);
        assertThat(realm.mappers).hasSize(1);
    }

    @Test
    @DisplayName("ensure repare un IdP admin sans URL ni clientId : URL publiques pour le navigateur, internes pour Keycloak, puis plus rien")
    void ensureRepairsIdpConfig() {
        FakeRealm realm = new FakeRealm(true);
        PlatformAdminFederation.Endpoints endpoints = new PlatformAdminFederation.Endpoints(
                "https://identity.example.test/", "http://graal-keycloak-http", "", "s3cret");

        assertThat(PlatformAdminFederation.ensure(realm.resource, endpoints))
                .anySatisfy(c -> assertThat(c).startsWith("configuration IdP").contains("authorizationUrl", "clientId"));
        assertThat(realm.config)
                .containsEntry("clientId", PlatformAdminFederation.DEFAULT_BROKER_CLIENT_ID)
                .containsEntry("clientSecret", "s3cret")
                .containsEntry("issuer", "https://identity.example.test/realms/admin")
                .containsEntry("authorizationUrl", "https://identity.example.test/realms/admin/protocol/openid-connect/auth")
                .containsEntry("logoutUrl", "https://identity.example.test/realms/admin/protocol/openid-connect/logout")
                .containsEntry("tokenUrl", "http://graal-keycloak-http/realms/admin/protocol/openid-connect/token")
                .containsEntry("jwksUrl", "http://graal-keycloak-http/realms/admin/protocol/openid-connect/certs")
                .containsEntry("userInfoUrl", "http://graal-keycloak-http/realms/admin/protocol/openid-connect/userinfo")
                .containsEntry("pkceEnabled", "true");
        assertThat(realm.updates).hasSize(1);

        // Keycloak rend le secret masque : il ne compte pas comme un ecart, rien n'est reecrit.
        realm.config.put("clientSecret", "**********");
        assertThat(PlatformAdminFederation.ensure(realm.resource, endpoints)).isEmpty();
        assertThat(realm.updates).hasSize(1);
    }

    @Test
    @DisplayName("Sans URL publique configuree, ensure ne reecrit pas la configuration de l'IdP")
    void ensureWithoutEndpointsLeavesIdpConfig() {
        FakeRealm realm = new FakeRealm(true);
        PlatformAdminFederation.ensure(realm.resource, PlatformAdminFederation.Endpoints.NONE);
        assertThat(realm.updates).isEmpty();
        assertThat(realm.config).doesNotContainKey("authorizationUrl");
    }

    @Test
    @DisplayName("ensure ne touche pas un realm sans IdP admin")
    void ensureSkipsRealmWithoutIdp() {
        FakeRealm realm = new FakeRealm(false);
        assertThat(PlatformAdminFederation.ensure(realm.resource)).isEmpty();
        assertThat(realm.roles).isEmpty();
        assertThat(realm.mappers).isEmpty();
    }

    @Test
    @DisplayName("Le rapprochement parcourt les realms de locataires, saute master et admin, tolere un realm en defaut")
    void syncReconcilesExistingRealms() {
        FakeRealm a = new FakeRealm(true);
        FakeRealm broken = new FakeRealm(true);
        when(broken.resource.roles()).thenThrow(new IllegalStateException("boom"));
        FakeRealm c = new FakeRealm(true);
        Keycloak kc = mock(Keycloak.class);
        RealmsResource realms = mock(RealmsResource.class);
        when(kc.realms()).thenReturn(realms);
        List<RealmRepresentation> reps = new ArrayList<>();
        for (String n : List.of("master", SharedConstants.ADMIN_REALM, "a", "broken", "c")) {
            RealmRepresentation r = new RealmRepresentation();
            r.setRealm(n);
            reps.add(r);
        }
        when(realms.findAll()).thenReturn(reps);
        when(kc.realm("a")).thenReturn(a.resource);
        when(kc.realm("broken")).thenReturn(broken.resource);
        when(kc.realm("c")).thenReturn(c.resource);

        @SuppressWarnings("unchecked")
        ObjectProvider<Keycloak> kcProvider = mock(ObjectProvider.class);
        @SuppressWarnings("unchecked")
        ObjectProvider<graal.systems.jdbc.cluster.LeaderElection> leader = mock(ObjectProvider.class);
        when(leader.getIfAvailable(any())).thenReturn(graal.systems.jdbc.cluster.LeaderElection.ALWAYS);
        PlatformAdminFederationSync sync = new PlatformAdminFederationSync(kcProvider, leader, true, Duration.ofMinutes(10),
                new PlatformAdminFederation.Endpoints("https://identity.example.test", "http://graal-keycloak-http", "", ""));

        // role + mappeur + configuration de l'IdP, pour a et c
        assertThat(sync.syncOnce(kc)).hasSize(6).allMatch(s -> s.startsWith("a : ") || s.startsWith("c : "));
        assertThat(a.mappers).hasSize(1);
        assertThat(c.mappers).hasSize(1);
        assertThat(sync.syncOnce(kc)).isEmpty();
        assertThat(a.roles).hasSize(1);
    }

    @Test
    @DisplayName("Un replica non leader ne rapproche rien")
    void nonLeaderDoesNothing() {
        Keycloak kc = mock(Keycloak.class);
        @SuppressWarnings("unchecked")
        ObjectProvider<graal.systems.jdbc.cluster.LeaderElection> leader = mock(ObjectProvider.class);
        graal.systems.jdbc.cluster.LeaderElection notLeader = mock(graal.systems.jdbc.cluster.LeaderElection.class);
        when(notLeader.isLeader()).thenReturn(false);
        when(leader.getIfAvailable(any())).thenReturn(notLeader);
        @SuppressWarnings("unchecked")
        ObjectProvider<Keycloak> kcProvider = mock(ObjectProvider.class);
        PlatformAdminFederationSync sync = new PlatformAdminFederationSync(kcProvider, leader, true, Duration.ofMinutes(10),
                PlatformAdminFederation.Endpoints.NONE);
        assertThat(sync.syncOnce(kc)).isEmpty();
        org.mockito.Mockito.verifyNoInteractions(kc);
    }
}
