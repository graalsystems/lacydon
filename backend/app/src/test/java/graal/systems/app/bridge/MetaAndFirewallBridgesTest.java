package graal.systems.app.bridge;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.AuthenticationType;
import graal.systems.core.FirewallRule;
import graal.systems.core.InternalAuthentication;
import graal.systems.core.Layer;
import graal.systems.core.Tenant;
import graal.systems.firewall.port.FirewallRuleManagerInputPort;
import graal.systems.meta.port.MetaManagerInputPort;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.security.core.Authentication;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

import static graal.systems.app.bridge.IamBridgesTest.assertNamedError;
import static graal.systems.app.bridge.InternalCallTest.currentAuthentication;
import static graal.systems.app.bridge.InternalCallTest.tenant;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The meta and firewall bridges: one test per bridge, plus the tenant reread and the identity of the internal
 * token.
 */
class MetaAndFirewallBridgesTest {

    private final InternalCall internalCall = new InternalCall("", "graal-internal", "platform-admin");
    private final List<Authentication> seen = new ArrayList<>();

    private <T> Mono<T> observed(T value) {
        return currentAuthentication().doOnNext(this.seen::add).flatMap(a -> Mono.justOrEmpty(value));
    }

    /**
     * The bridge is CALLED from a non-blocking Reactor thread, not only subscribed: a
     * {@code block()} at assembly would also throw {@code IllegalStateException}.
     */
    private static <T> T call(Supplier<Mono<T>> mono) {
        return Mono.defer(mono).subscribeOn(Schedulers.parallel()).block();
    }

    private static <T> List<T> callMany(Supplier<Flux<T>> flux) {
        return Flux.defer(flux).collectList().subscribeOn(Schedulers.parallel()).block();
    }

    @Test
    @DisplayName("system: MetaRepositoryAdapter, layers by identifier OR name, explicit 404")
    void systemMetaRepositoryBridge() {
        graal.systems.meta.port.TenantManagerInputPort tenants = mock(graal.systems.meta.port.TenantManagerInputPort.class);
        MetaManagerInputPort meta = mock(MetaManagerInputPort.class);
        Tenant metaTenant = tenant("energie-demo");
        when(tenants.findTenantById("energie-demo")).thenReturn(Mono.just(metaTenant).hide());
        when(tenants.findTenantById("unknown")).thenReturn(Mono.<Tenant>empty().hide());
        Layer layer = new Layer();
        layer.setName("default");
        when(meta.findLayers(metaTenant)).thenReturn(observed(layer).flux());
        when(meta.findLayerByIdOrName(metaTenant, "default")).thenReturn(observed(layer));
        when(meta.findLayerByIdOrName(metaTenant, "absent")).thenReturn(observed(null));

        @SuppressWarnings("unchecked")
        org.springframework.beans.factory.ObjectProvider<graal.systems.meta.port.CatalogSyncInputPort> sync =
                mock(org.springframework.beans.factory.ObjectProvider.class);
        var bridge = new MetaBridges(this.internalCall, tenants, meta, sync).systemMetaRepositoryBridge();

        assertThat(callMany(() -> bridge.findLayers(tenant("energie-demo"))))
                .containsExactly(layer);
        // The handler called findLayerByIdOrName (the "default" layer is no longer created on read: 2026-10-19).
        assertThat(call(() -> bridge.findLayerById(tenant("energie-demo"), "default"))).isSameAs(layer);
        verify(meta).findLayerByIdOrName(same(metaTenant), eq("default"));
        assertNamedError(() -> call(() -> bridge.findLayerById(tenant("energie-demo"), "absent")), "LAYER_NOT_FOUND");
        assertNamedError(() -> call(() -> bridge.findLayerById(tenant("unknown"), "default")), "TENANT_NOT_FOUND");
        assertInternal(3);
    }

    @Test
    @DisplayName("lineage: the 'lineage' layer is looked up by TECHNICAL NAME only — a user layer named 'lineage' is not adopted")
    void lineageLayerByTechnicalNameOnly() {
        graal.systems.meta.port.TenantManagerInputPort tenants = mock(graal.systems.meta.port.TenantManagerInputPort.class);
        MetaManagerInputPort meta = mock(MetaManagerInputPort.class);
        Tenant metaTenant = tenant("energie-demo");
        when(tenants.findTenantById("energie-demo")).thenReturn(Mono.just(metaTenant));
        Layer usurper = new Layer();
        usurper.setId("layer-user");
        usurper.setName("lineage");
        usurper.setTechnicalName("a-moi");
        when(meta.findLayers(metaTenant)).thenReturn(Flux.just(usurper));
        org.mockito.ArgumentCaptor<Layer> created = org.mockito.ArgumentCaptor.forClass(Layer.class);
        when(meta.createLayer(same(metaTenant), created.capture())).thenReturn(Mono.error(new IllegalStateException("test stop")));
        @SuppressWarnings("unchecked")
        org.springframework.beans.factory.ObjectProvider<graal.systems.meta.port.CatalogSyncInputPort> sync =
                mock(org.springframework.beans.factory.ObjectProvider.class);
        var bridge = new MetaBridges(this.internalCall, tenants, meta, sync).systemMetaRepositoryBridge();

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> call(() -> bridge.syncTable(tenant("energie-demo"),
                        new graal.systems.system.adapter.MetaRepositoryAdapter.CatalogEntry("lineage", "s3://energie", "curated/ventes", "d", null,
                                "s3://energie/curated/ventes", List.of(), java.util.Map.of()))))
                .hasMessageContaining("test stop");
        assertThat(created.getValue().getTechnicalName()).isEqualTo("lineage");
        verify(meta, never()).findDatabaseByIdOrName(any(), same(usurper), any());
    }

    @Test
    @DisplayName("system: FirewallRegistryAdapter, the tenant identifier resolved as X-Tenant")
    void systemFirewallRegistryBridge() {
        graal.systems.firewall.port.TenantManagerInputPort tenants = mock(graal.systems.firewall.port.TenantManagerInputPort.class);
        FirewallRuleManagerInputPort rules = mock(FirewallRuleManagerInputPort.class);
        Tenant firewallTenant = tenant("energie-demo");
        when(tenants.findTenantById("energie-demo")).thenReturn(Mono.just(firewallTenant).hide());
        when(tenants.findTenantById("unknown")).thenReturn(Mono.<Tenant>empty().hide());
        FirewallRule rule = new FirewallRule();
        rule.setId("r1");
        when(rules.findFirewallRules(firewallTenant)).thenReturn(observed(rule).flux());

        var bridge = new FirewallBridges(this.internalCall, tenants, rules).systemFirewallRegistryBridge();

        assertThat(callMany(() -> bridge.findFirewallRules("energie-demo")))
                .containsExactly(rule);
        assertNamedError(() -> callMany(() -> bridge.findFirewallRules("unknown")),
                "TENANT_NOT_FOUND");
        verify(rules, never()).findFirewallRules(same(tenant("unknown")));
        verify(rules).findFirewallRules(any());
        assertInternal(1);
    }

    private void assertInternal(int calls) {
        assertThat(this.seen).hasSize(calls).allSatisfy(a -> {
            assertThat(((InternalAuthentication) a).getType()).isEqualTo(AuthenticationType.CLIENT);
            assertThat(((InternalAuthentication) a).getTenantId()).isEqualTo("energie-demo");
        });
    }
}
