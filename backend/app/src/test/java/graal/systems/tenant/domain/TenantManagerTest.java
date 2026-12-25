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

/** A tenant's lifecycle: the identifier, the duplicate, and the cache on deletion (workstream 11). */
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
        when(this.registry.findTenantIds()).thenReturn(reactor.core.publisher.Flux.empty());
        when(this.registry.findFormerTenants()).thenReturn(reactor.core.publisher.Flux.empty());
    }

    private TenantManager newManager() {
        InstantFactory clock = () -> Instant.parse("2026-09-25T12:00:00Z");
        // Empty `ObjectProvider`: the purge port is OPTIONAL, and this test must keep
        // measuring deletion as it is without it (cf. TenantDataPurgeAdapter).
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
    @DisplayName("audit R3.6: an update on replica A invalidates replica B's cache")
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
        assertThat(b.findTenantByTenantId("energie-demo").block().getName()).as("B serves its cache").isEqualTo("v1");
        when(this.registry.updateTenant(any())).thenReturn(Mono.just(v2));
        a.updateTenant(v1, v2).block();

        assertThat(b.findTenantByTenantId("energie-demo").block().getName()).as("B reads again after the invalidation broadcast by A").isEqualTo("v2");
    }

    @Test
    @DisplayName("audit R3.6: on resumption of a cut listening (RESYNC), the replica empties its whole cache")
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

    @Test
    @DisplayName("no two identifiers that the API admits share a lake schema or a bucket")
    void admittedIdentifiersNeverShare() {
        List<String> ids = new java.util.ArrayList<>(List.of("ab-libraries", "ab-projects", "ab-datalake", "a".repeat(50)));
        List<String> parts = List.of("a", "b", "1", "-");
        List<String> words = List.of("");
        for (int length = 1; length <= 5; length++) {
            words = words.stream().flatMap(w -> parts.stream().map(w::concat)).toList();
            words.stream().filter(w -> TenantManager.TENANT_ID.matcher(w).matches()).forEach(ids::add);
        }
        assertThat(ids.stream().map(graal.systems.core.TenantIdentifiers::lakeSchema)).doesNotHaveDuplicates();
        assertThat(ids.stream().flatMap(id -> java.util.stream.Stream.of("-libraries", "-projects", "-datalake").map(id::concat)))
                .doesNotHaveDuplicates();
        assertThat(List.of("ab_c", "Ab", "a.b")).noneMatch(id -> TenantManager.TENANT_ID.matcher(id).matches());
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
    @DisplayName("a provided id is honored: the demo wants `X-Tenant: energie-demo`, not a UUID")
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
    @DisplayName("creation: the realm (idp), then the row (registry), then the resources, then the enriched rewrite")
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
    @DisplayName("without an id, a UUID — previous behavior")
    void withoutAnIdAUuidIsGenerated() {
        when(this.registry.findTenantById(any())).thenReturn(Mono.empty());
        happyPath();

        Tenant created = this.manager.createTenant(tenant(null)).block();

        assertThat(created.getId()).hasSize(36).matches("[0-9a-f-]{36}");
    }

    @Test
    @DisplayName("a malformed id is refused BEFORE any creation (it becomes a header, a URL, a bucket)")
    void aMalformedIdIsRefusedBeforeAnything() {
        assertThatThrownBy(() -> this.manager.createTenant(tenant("Energie Demo!")).block())
                .isInstanceOf(InternalException.class)
                .hasMessageContaining("Tenant id must match");

        verify(this.identity, never()).createTenant(any());
        verify(this.registry, never()).createTenant(any());
    }

    @Test
    @DisplayName("a duplicate is refused BEFORE any creation: the compensation deletes by id, it would have erased the existing one")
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
    @DisplayName("deletion invalidates the cache: otherwise the tenant stays resolved — and authenticated — for 60 minutes")
    void deletingATenantInvalidatesTheCache() {
        Tenant existing = tenant("energie-demo");
        when(this.registry.findTenantById("energie-demo")).thenReturn(Mono.just(existing));
        when(this.identity.deleteTenant(any())).thenReturn(Mono.empty());
        when(this.platform.deleteTenantResources(any())).thenReturn(Mono.just(existing));
        when(this.registry.retireTenantById(eq("energie-demo"), any())).thenReturn(Mono.empty());

        // A read first: it is what fills the cache.
        assertThat(this.manager.findTenantByTenantId("energie-demo").block()).isNotNull();
        this.manager.deleteTenantByTenantId("energie-demo").block();

        // After deletion, the read must go back to the database (which no longer finds it).
        when(this.registry.findTenantById("energie-demo")).thenReturn(Mono.empty());
        assertThat(this.manager.findTenantByTenantId("energie-demo").block()).isNull();
        // 3 calls: the initial read, the deletion's, and the one after — so the cache was indeed emptied.
        verify(this.registry, org.mockito.Mockito.times(3)).findTenantById("energie-demo");
    }

    @Test
    @DisplayName("a caller that hangs up does not stop the deletion in the middle")
    void aCallerThatHangsUpDoesNotStopTheDeletion() {
        Tenant existing = tenant("energie-demo");
        reactor.core.publisher.Sinks.Empty<Void> realm = reactor.core.publisher.Sinks.empty();
        java.util.concurrent.atomic.AtomicBoolean rowDeleted = new java.util.concurrent.atomic.AtomicBoolean();
        when(this.registry.findTenantById("energie-demo")).thenReturn(Mono.just(existing));
        when(this.identity.deleteTenant(any())).thenReturn(realm.asMono());
        when(this.platform.deleteTenantResources(any())).thenReturn(Mono.just(existing));
        when(this.registry.retireTenantById(eq("energie-demo"), any())).thenReturn(Mono.fromRunnable(() -> rowDeleted.set(true)));

        this.manager.deleteTenantByTenantId("energie-demo").subscribe().dispose();
        realm.tryEmitEmpty();

        assertThat(rowDeleted).isTrue();
    }

    @Test
    @DisplayName("the NOT NULL columns that only the caller knows are required BEFORE creating the realm")
    void nameAndEmailAreRequiredUpFront() {
        Tenant withoutName = tenant("energie-demo");
        withoutName.setName(null);
        assertThatThrownBy(() -> this.manager.createTenant(withoutName).block())
                .isInstanceOf(InternalException.class)
                .hasMessageContaining("name");

        Tenant withoutEmail = tenant("energie-demo");
        withoutEmail.setEmail("  ");
        assertThatThrownBy(() -> this.manager.createTenant(withoutEmail).block())
                .isInstanceOf(InternalException.class)
                .hasMessageContaining("email");

        // No Keycloak realm created, no row: that is the whole point of refusing at the entry.
        verify(this.identity, never()).createTenant(any());
        verify(this.registry, never()).createTenant(any());
    }

    @Test
    @DisplayName("the platform tenant cannot be deleted")
    void theAdminTenantCannotBeDeleted() {
        assertThatThrownBy(() -> this.manager.deleteTenantByTenantId("graal-admin").block())
                .isInstanceOf(InternalException.class)
                .hasMessageContaining("Can delete admin tenant");
        verify(this.identity, never()).deleteTenant(any());
    }

    @Test
    @DisplayName("reprovisioning: the resources on the tenant IN THE DATABASE, then rewrite and cache invalidated")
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
    @DisplayName("reprovisioning of an unknown tenant: empty, no adapter called")
    void reprovisionStorageOfAnUnknownTenantIsEmpty() {
        when(this.registry.findTenantById("unknown")).thenReturn(Mono.empty());
        assertThat(this.manager.reprovisionStorage("unknown").block()).isNull();
        verify(this.platform, never()).createTenantResources(any());
    }
}
