package graal.systems.app.bridge;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.InternalAuthentication;
import graal.systems.core.Tenant;
import graal.systems.meta.adapter.TablePreviewAdapter;
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.RbacService;
import graal.systems.system.DataWarehouse;
import graal.systems.system.TrinoOptions;
import graal.systems.system.port.DataWarehouseManagerInputPort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.domain.PageImpl;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static graal.systems.app.bridge.InternalCallTest.currentAuthentication;
import static graal.systems.app.bridge.InternalCallTest.tenant;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Security review of 2026-10-20, defect 1: the permission that decides on the min/max bounds of the statistics is
 * THAT of the preview — {@code /datawarehouse/read} on the platform's trino warehouse — checked under
 * the CALLER's identity; only the lookup of the warehouse goes through the platform identity.
 */
class CatalogBridgesTest {

    final Tenant tenant = tenant("energie-demo");
    final List<Authentication> searchedAs = new ArrayList<>();
    final List<Authentication> checkedAs = new ArrayList<>();
    DataWarehouseManagerInputPort warehouses;
    RbacService rbac;
    TablePreviewAdapter bridge;

    static DataWarehouse trino(String id) {
        DataWarehouse w = new DataWarehouse();
        w.setId(id);
        w.setOptions(new TrinoOptions());
        return w;
    }

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        this.warehouses = mock(DataWarehouseManagerInputPort.class);
        this.rbac = mock(RbacService.class);
        // the permission: only "reader-warehouse" holds /datawarehouse/read on dw-1
        when(this.rbac.hasPermission(any(Tenant.class), eq(CommonActions.DATAWAREHOUSE), anyString(), eq(CommonActions.DATAWAREHOUSE_READ)))
                .thenAnswer(inv -> currentAuthentication().doOnNext(this.checkedAs::add)
                        .map(a -> "reader-warehouse".equals(a.getName()) && "dw-1".equals(inv.getArgument(2)))
                        .defaultIfEmpty(false));
        this.bridge = new CatalogBridges(mock(ObjectProvider.class), this.warehouses, new InternalCall("", "graal-internal", "platform-admin"),
                this.rbac, "iceberg").metaTablePreviewBridge(mock(ObjectProvider.class));
    }

    void warehouses(DataWarehouse... found) {
        // ADR 0104 D3: "the tenant's Trino" (the oldest running dedicated one), found under the platform identity
        when(this.warehouses.findTenantTrino(any())).thenAnswer(inv -> currentAuthentication().doOnNext(this.searchedAs::add)
                .flatMap(a -> found.length == 0 ? reactor.core.publisher.Mono.<DataWarehouse>empty() : reactor.core.publisher.Mono.just(found[0]))
                .switchIfEmpty(reactor.core.publisher.Mono.defer(() -> found.length == 0 ? reactor.core.publisher.Mono.empty()
                        : reactor.core.publisher.Mono.just(found[0]))));
    }

    Boolean allows(String caller) {
        return this.bridge.allowsPreview(this.tenant)
                .contextWrite(ReactiveSecurityContextHolder.withAuthentication(new TestingAuthenticationToken(caller, null)))
                .block(Duration.ofSeconds(5));
    }

    @Test
    @DisplayName("warehouse reader: true; reader of the catalog only: false; the permission is checked under the CALLER's identity")
    void rightOfTheCaller() {
        warehouses(trino("dw-1"));
        assertThat(allows("reader-warehouse")).isTrue();
        assertThat(allows("reader-catalogue")).isFalse();
        assertThat(this.checkedAs).extracting(Authentication::getName).containsExactly("reader-warehouse", "reader-catalogue");
        assertThat(this.checkedAs).noneMatch(InternalAuthentication.class::isInstance);
        // the warehouse lookup, for its part, under the platform identity (to tell 501 from 403)
        assertThat(this.searchedAs).hasSize(2).allMatch(InternalAuthentication.class::isInstance);
    }

    @Test
    @DisplayName("no trino warehouse (no preview possible): false, without checking a permission")
    void noTrinoWarehouse() {
        warehouses();
        assertThat(allows("reader-warehouse")).isFalse();
        verify(this.rbac, never()).hasPermission(any(Tenant.class), anyString(), anyString(), anyString());
    }

    @Test
    @DisplayName("ADR 0133: a preview and a query of the assistant read as the caller, never as the platform")
    void theReaderIsTheCaller() {
        warehouses(trino("dw-1"));
        List<Authentication> readAs = new ArrayList<>();
        when(this.warehouses.queryDataWarehouse(any(), any(), any())).thenAnswer(inv -> currentAuthentication().doOnNext(readAs::add)
                .then(reactor.core.publisher.Mono.empty()));
        var caller = ReactiveSecurityContextHolder.withAuthentication(new TestingAuthenticationToken("reader-warehouse", null));

        this.bridge.preview(this.tenant, new graal.systems.core.catalog.TableEngine("iceberg", "ns", "t"), 5)
                .contextWrite(caller).block(Duration.ofSeconds(5));
        new AiBridges(this.warehouses, mock(graal.systems.meta.port.MetaManagerInputPort.class),
                mock(graal.systems.code.port.LowCodeManagerInputPort.class), tools.jackson.databind.json.JsonMapper.builder().build())
                .aiDataQueryBridge().query(this.tenant, null, "SELECT 1", 5)
                .contextWrite(caller).block(Duration.ofSeconds(5));

        assertThat(readAs).extracting(Authentication::getName).containsExactly("reader-warehouse", "reader-warehouse");
        assertThat(readAs).noneMatch(InternalAuthentication.class::isInstance);
    }
}
