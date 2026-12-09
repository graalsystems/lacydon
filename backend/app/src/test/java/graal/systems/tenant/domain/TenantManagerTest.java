// SPDX-License-Identifier: Apache-2.0
package graal.systems.tenant.domain;

import graal.systems.core.InternalException;
import graal.systems.core.Metadata;
import graal.systems.core.Tenant;
import graal.systems.core.date.InstantFactory;
import graal.systems.jdbc.cluster.LocalReplicaBus;
import graal.systems.jdbc.cluster.ReplicaBus;
import graal.systems.tenant.adapter.TenantIdentityAdapter;
import graal.systems.tenant.adapter.TenantPlatformAdapter;
import graal.systems.tenant.adapter.TenantRegistryAdapter;
import graal.systems.tenant.adapter.TenantDataPurgeAdapter;
import org.springframework.beans.factory.ObjectProvider;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Le cycle de vie d'un locataire : l'identifiant, le doublon, et le cache a la suppression (chantier 11). */
class TenantManagerTest {

    private TenantRegistryAdapter registry;
    private TenantIdentityAdapter identity;
    private TenantPlatformAdapter platform;
    private TenantManager manager;

    @BeforeEach
    void before() {
        this.registry = mock(TenantRegistryAdapter.class);
        this.identity = mock(TenantIdentityAdapter.class);
        this.platform = mock(TenantPlatformAdapter.class);
        this.manager = newManager();
        when(this.platform.isSupported("minio")).thenReturn(true);
    }

    private TenantManager newManager() {
        InstantFactory clock = () -> Instant.parse("2026-09-25T12:00:00Z");
        // `ObjectProvider` vide : le port de purge est FACULTATIF, et ce test doit continuer de
        // mesurer la suppression telle qu'elle est sans lui (cf. TenantDataPurgeAdapter).
        TenantManager manager = new TenantManager(this.registry, this.identity, List.of(this.platform),
                new ObjectProvider<TenantDataPurgeAdapter>() {
                    @Override
                    public TenantDataPurgeAdapter getObject(Object... args) {
                        throw new UnsupportedOperationException();
                    }

                    @Override
                    public TenantDataPurgeAdapter getObject() {
                        throw new UnsupportedOperationException();
                    }

                    @Override
                    public TenantDataPurgeAdapter getIfAvailable() {
                        return null;
                    }

                    @Override
                    public TenantDataPurgeAdapter getIfUnique() {
                        return null;
                    }
                }, clock);
        ReflectionTestUtils.setField(manager, "s3AdminType", "minio");
        return manager;
    }

    @Test
    @DisplayName("audit R3.6 : une mise à jour sur la réplique A invalide le cache de la réplique B")
    void updateOnAInvalidatesB() {
        LocalReplicaBus bus = new LocalReplicaBus();
        TenantManager a = newManager();
        TenantManager b = newManager();
        a.setReplicaBus(bus);
        b.setReplicaBus(bus);
        Tenant v1 = tenant("energie-demo");
        v1.setName("v1");
        Tenant v2 = tenant("energie-demo");
        v2.setName("v2");
        when(this.registry.findTenantById("energie-demo")).thenReturn(Mono.just(v1));
        assertThat(b.findTenantByTenantId("energie-demo").block().getName()).isEqualTo("v1");

        when(this.registry.findTenantById("energie-demo")).thenReturn(Mono.just(v2));
        assertThat(b.findTenantByTenantId("energie-demo").block().getName()).as("B sert son cache").isEqualTo("v1");
        when(this.registry.updateTenant(any())).thenReturn(Mono.just(v2));
        a.updateTenant(v1, v2).block();

        assertThat(b.findTenantByTenantId("energie-demo").block().getName()).as("B relit après l'invalidation diffusée par A").isEqualTo("v2");
    }

    @Test
    @DisplayName("audit R3.6 : à la reprise d'une écoute coupée (RESYNC), la réplique vide tout son cache")
    void resyncEmptiesTheCache() {
        LocalReplicaBus bus = new LocalReplicaBus();
        TenantManager b = newManager();
        b.setReplicaBus(bus);
        Tenant v1 = tenant("energie-demo");
        v1.setName("v1");
        when(this.registry.findTenantById("energie-demo")).thenReturn(Mono.just(v1));
        b.findTenantByTenantId("energie-demo").block();
        Tenant v2 = tenant("energie-demo");
        v2.setName("v2");
        when(this.registry.findTenantById("energie-demo")).thenReturn(Mono.just(v2));

        bus.publish(TenantManager.CACHE_CHANNEL, ReplicaBus.RESYNC).block();

        assertThat(b.findTenantByTenantId("energie-demo").block().getName()).isEqualTo("v2");
    }

    private static Tenant tenant(String id) {
        Tenant t = new Tenant();
        t.setId(id);
        t.setName("Energie Demo");
        t.setEmail("claire@energie-demo.test");
        t.setMetadata(new Metadata());
        return t;
    }

    private void happyPath() {
        when(this.identity.createTenant(any())).thenAnswer(i -> Mono.just(i.getArgument(0)));
        when(this.registry.createTenant(any())).thenAnswer(i -> Mono.just(i.getArgument(0)));
        when(this.platform.createTenantResources(any())).thenAnswer(i -> Mono.just(i.getArgument(0)));
        when(this.platform.enrichMetadata(any())).thenAnswer(i -> Mono.just(i.getArgument(0)));
        when(this.registry.updateTenant(any())).thenAnswer(i -> Mono.just(i.getArgument(0)));
    }

    @Test
    @DisplayName("un identifiant fourni est honore : la demo veut `X-Tenant: energie-demo`, pas un UUID")
    void aProvidedIdIsKept() {
        when(this.registry.findTenantById("energie-demo")).thenReturn(Mono.empty());
        happyPath();

        Tenant created = this.manager.createTenant(tenant("energie-demo")).block();

        assertThat(created.getId()).isEqualTo("energie-demo");
        assertThat(created.getRealm()).startsWith("energie-demo-");
        assertThat(created.getType()).isEqualTo(TenantManager.DEFAULT_TENANT_TYPE);
        assertThat(created.getSku()).isEqualTo(TenantManager.DEFAULT_TENANT_SKU);
    }

    @Test
    @DisplayName("création : le realm (idp), puis la ligne (registre), puis les ressources, puis la réécriture enrichie")
    void provisionGoesIdpThenRegistryThenResources() {
        when(this.registry.findTenantById("energie-demo")).thenReturn(Mono.empty());
        happyPath();

        this.manager.createTenant(tenant("energie-demo")).block();

        org.mockito.InOrder order = org.mockito.Mockito.inOrder(this.identity, this.registry, this.platform);
        order.verify(this.identity).createTenant(any());
        order.verify(this.registry).createTenant(any());
        order.verify(this.platform).createTenantResources(any());
        order.verify(this.platform).enrichMetadata(any());
        order.verify(this.registry).updateTenant(any());
    }

    @Test
    @DisplayName("sans identifiant, un UUID — comportement d'avant")
    void withoutAnIdAUuidIsGenerated() {
        when(this.registry.findTenantById(any())).thenReturn(Mono.empty());
        happyPath();

        Tenant created = this.manager.createTenant(tenant(null)).block();

        assertThat(created.getId()).hasSize(36).matches("[0-9a-f-]{36}");
    }

    @Test
    @DisplayName("un identifiant mal forme est refuse AVANT toute creation (il devient un en-tete, une URL, un bucket)")
    void aMalformedIdIsRefusedBeforeAnything() {
        assertThatThrownBy(() -> this.manager.createTenant(tenant("Energie Demo!")).block())
                .isInstanceOf(InternalException.class)
                .hasMessageContaining("Tenant id must match");

        verify(this.identity, never()).createTenant(any());
        verify(this.registry, never()).createTenant(any());
    }

    @Test
    @DisplayName("un doublon est refuse AVANT toute creation : la compensation supprime par id, elle aurait efface l'existant")
    void aDuplicateIsRefusedBeforeAnything() {
        when(this.registry.findTenantById("energie-demo")).thenReturn(Mono.just(tenant("energie-demo")));

        assertThatThrownBy(() -> this.manager.createTenant(tenant("energie-demo")).block())
                .isInstanceOf(InternalException.class)
                .hasMessageContaining("already exists");

        verify(this.identity, never()).createTenant(any());
        verify(this.registry, never()).createTenant(any());
        verify(this.registry, never()).deleteTenantById(any());
    }

    @Test
    @DisplayName("la suppression invalide le cache : sinon le locataire reste resolu — et authentifie — pendant 60 minutes")
    void deletingATenantInvalidatesTheCache() {
        Tenant existing = tenant("energie-demo");
        when(this.registry.findTenantById("energie-demo")).thenReturn(Mono.just(existing));
        when(this.identity.deleteTenant(any())).thenReturn(Mono.empty());
        when(this.platform.deleteTenantResources(any())).thenReturn(Mono.just(existing));
        when(this.registry.deleteTenantById("energie-demo")).thenReturn(Mono.empty());

        // Une lecture d'abord : c'est elle qui remplit le cache.
        assertThat(this.manager.findTenantByTenantId("energie-demo").block()).isNotNull();
        this.manager.deleteTenantByTenantId("energie-demo").block();

        // Apres la suppression, la lecture doit repartir en base (qui, elle, ne le trouve plus).
        when(this.registry.findTenantById("energie-demo")).thenReturn(Mono.empty());
        assertThat(this.manager.findTenantByTenantId("energie-demo").block()).isNull();
        // 3 appels : la lecture initiale, celle de la suppression, et celle d'apres — donc le cache a bien ete vide.
        verify(this.registry, org.mockito.Mockito.times(3)).findTenantById("energie-demo");
    }

    @Test
    @DisplayName("les colonnes NOT NULL que seul l'appelant connait sont exigees AVANT de creer le realm")
    void nameAndEmailAreRequiredUpFront() {
        Tenant sansNom = tenant("energie-demo");
        sansNom.setName(null);
        assertThatThrownBy(() -> this.manager.createTenant(sansNom).block())
                .isInstanceOf(InternalException.class)
                .hasMessageContaining("name");

        Tenant sansCourriel = tenant("energie-demo");
        sansCourriel.setEmail("  ");
        assertThatThrownBy(() -> this.manager.createTenant(sansCourriel).block())
                .isInstanceOf(InternalException.class)
                .hasMessageContaining("email");

        // Aucun realm Keycloak cree, aucune ligne : c'est tout l'interet de refuser a l'entree.
        verify(this.identity, never()).createTenant(any());
        verify(this.registry, never()).createTenant(any());
    }

    @Test
    @DisplayName("le locataire plateforme ne se supprime pas")
    void theAdminTenantCannotBeDeleted() {
        assertThatThrownBy(() -> this.manager.deleteTenantByTenantId("graal-admin").block())
                .isInstanceOf(InternalException.class)
                .hasMessageContaining("Can delete admin tenant");
        verify(this.identity, never()).deleteTenant(any());
    }

    @Test
    @DisplayName("reprovisionnement : les ressources sur le locataire EN BASE, puis réécriture et cache invalidé")
    void reprovisionStorageRunsTheAdapterOnTheStoredTenant() {
        Tenant stored = tenant("energie-demo");
        when(this.registry.findTenantById("energie-demo")).thenReturn(Mono.just(stored));
        when(this.platform.createTenantResources(stored)).thenReturn(Mono.just(stored));
        when(this.platform.enrichMetadata(stored)).thenReturn(Mono.just(stored));
        when(this.registry.updateTenant(stored)).thenReturn(Mono.just(stored));

        assertThat(this.manager.reprovisionStorage("energie-demo").block()).isSameAs(stored);
        verify(this.registry).updateTenant(stored);
        assertThat(stored.getUpdated()).isEqualTo(Instant.parse("2026-09-25T12:00:00Z"));
    }

    @Test
    @DisplayName("reprovisionnement d'un locataire inconnu : vide, aucun adaptateur appelé")
    void reprovisionStorageOfAnUnknownTenantIsEmpty() {
        when(this.registry.findTenantById("inconnu")).thenReturn(Mono.empty());
        assertThat(this.manager.reprovisionStorage("inconnu").block()).isNull();
        verify(this.platform, never()).createTenantResources(any());
    }
}
