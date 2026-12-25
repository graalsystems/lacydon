package graal.systems.app.bridge;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.core.catalog.EngineColumn;
import graal.systems.core.catalog.EngineTable;
import graal.systems.core.catalog.TableEngine;
import graal.systems.core.extension.LakeColumn;
import graal.systems.core.extension.LakeTable;
import graal.systems.meta.port.CatalogSyncInputPort;
import graal.systems.meta.port.TableAccessInputPort;
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.GrantedResources;
import graal.systems.security.rbac.RbacService;
import graal.systems.system.adapter.LakeCatalogAdapter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.security.core.Authentication;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static graal.systems.app.bridge.InternalCallTest.currentAuthentication;
import static graal.systems.app.bridge.InternalCallTest.tenant;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** ADR 0133: the rights say "every table", or only the catalog can tell which; the list is asked in one question. */
class LakeCatalogBridgeTest {

    final Tenant tenant = tenant("energie-demo");
    final TableEngine sales = new TableEngine("iceberg", "t_energie_demo", "sales");
    final TableAccessInputPort catalog = mock(TableAccessInputPort.class);
    final CatalogSyncInputPort synchronization = mock(CatalogSyncInputPort.class);
    final RbacService rights = mock(RbacService.class);
    LakeCatalogAdapter bridge;

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> provider(T bean) {
        ObjectProvider<T> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(bean);
        when(provider.getObject()).thenReturn(bean);
        return provider;
    }

    @BeforeEach
    void setUp() {
        this.bridge = new CatalogAccessBridges().systemLakeCatalogBridge(provider(this.catalog), provider(this.synchronization),
                provider(this.rights), provider(new InternalCall("", "graal-internal", "platform-admin")));
    }

    private void granted(GrantedResources granted) {
        when(this.rights.grantedResources(any(Tenant.class), eq(CommonActions.CATALOG), eq(CommonActions.CATALOG_READ), anyString(), anyString()))
                .thenReturn(Mono.just(granted));
    }

    @Test
    @DisplayName("a right on the whole organization reads a table the catalog has never seen")
    void theWholeOrganization() {
        granted(GrantedResources.ALL);

        assertThat(this.bridge.mayRead(this.tenant, "user", "u1", this.sales).block()).isTrue();
        assertThat(this.bridge.readableAmong(this.tenant, "user", "u1", Set.of(this.sales)).collectList().block()).containsExactly(this.sales);
        verify(this.catalog, never()).mayRead(any(), any(), any(), any());
        verify(this.catalog, never()).readableEngineTables(any(), any(), any());
    }

    @Test
    @DisplayName("otherwise the catalog decides, once for a whole list")
    void oneQuestionForAList() {
        granted(GrantedResources.of(Set.of("t1")));
        Set<TableEngine> asked = IntStream.range(0, 3000).mapToObj(i -> new TableEngine("iceberg", "t_energie_demo", "t" + i))
                .collect(Collectors.toSet());
        TableEngine readable = new TableEngine("iceberg", "t_energie_demo", "t7");
        when(this.catalog.readableEngineTables(this.tenant, "user", "u1")).thenReturn(Flux.just(readable, this.sales));
        when(this.catalog.mayRead(this.tenant, "user", "u1", this.sales)).thenReturn(Mono.just(false));

        assertThat(this.bridge.readableAmong(this.tenant, "user", "u1", asked).collectList().block()).containsExactly(readable);
        assertThat(this.bridge.mayRead(this.tenant, "user", "u1", this.sales).block()).isFalse();
        verify(this.catalog, times(1)).readableEngineTables(any(), any(), any());
    }

    @Test
    @DisplayName("reading a table again writes the catalog as the platform, then tells what it now knows")
    void refresh() {
        List<Authentication> synchronizedAs = new ArrayList<>();
        List<String> steps = new ArrayList<>();
        when(this.synchronization.onTableChanged(this.tenant, "t_energie_demo", "sales"))
                .thenReturn(currentAuthentication().doOnNext(synchronizedAs::add).doOnNext(a -> steps.add("synchronized"))
                        .thenReturn(engineTable("iban")));
        LakeTable known = new LakeTable("t1", this.sales, List.of(new LakeColumn("iban", "varchar", "pii", true)));
        when(this.catalog.knownTable(this.tenant, this.sales)).thenReturn(Mono.defer(() -> {
            steps.add("described");
            return Mono.just(known);
        }));

        assertThat(this.bridge.refresh(this.tenant, this.sales).block()).isEqualTo(known);

        assertThat(steps).containsExactly("synchronized", "described");
        assertThat(synchronizedAs).hasSize(1);
    }

    private static EngineTable engineTable(String... columns) {
        return new EngineTable("t_energie_demo", "sales", "s3://b/t_energie_demo/sales", "parquet",
                IntStream.range(0, columns.length).mapToObj(i -> new EngineColumn(i + 1, columns[i], "string", "varchar", false, i, null)).toList(),
                null, null, "m1", Map.of(), "u1");
    }

    @Test
    @DisplayName("a column the table has now and the catalog does not say is one nobody has classified, not one nobody asks about")
    void whatTheCatalogDoesNotSayYet() {
        LakeColumn known = new LakeColumn("iban", "varchar", "pii", true, 1);
        when(this.synchronization.onTableChanged(this.tenant, "t_energie_demo", "sales")).thenReturn(Mono.just(engineTable("iban", "ssn")));
        when(this.catalog.knownTable(this.tenant, this.sales)).thenReturn(Mono.just(new LakeTable("t1", this.sales, List.of(known), "u0")));

        assertThat(this.bridge.refresh(this.tenant, this.sales).block())
                .isEqualTo(new LakeTable("t1", this.sales, List.of(known, new LakeColumn("ssn", "varchar", null, false)), "u0"));
    }

    @Test
    @DisplayName("a table that is there and that the catalog does not say is an error, not a name nobody has ever known")
    void thereButNotSaid() {
        when(this.catalog.knownTable(this.tenant, this.sales)).thenReturn(Mono.empty());
        when(this.synchronization.onTableChanged(this.tenant, "t_energie_demo", "sales")).thenReturn(Mono.just(engineTable("iban")));
        assertThatThrownBy(() -> this.bridge.refresh(this.tenant, this.sales).block()).hasMessageContaining("does not say");

        when(this.synchronization.onTableChanged(this.tenant, "t_energie_demo", "sales")).thenReturn(Mono.empty());
        assertThat(this.bridge.refresh(this.tenant, this.sales).blockOptional()).isEmpty();
    }

    @Test
    @DisplayName("a table that cannot be read again is an error, not the old description")
    void aFailedRefresh() {
        when(this.synchronization.onTableChanged(any(), anyString(), anyString())).thenReturn(Mono.error(new IllegalStateException("down")));
        when(this.catalog.knownTable(this.tenant, this.sales)).thenReturn(Mono.just(new LakeTable("t1", this.sales, List.of())));

        assertThatThrownBy(() -> this.bridge.refresh(this.tenant, this.sales).block()).hasMessageContaining("down");
    }
}
