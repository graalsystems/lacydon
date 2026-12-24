package graal.systems.meta.domain;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.InternalException;
import graal.systems.core.Layer;
import graal.systems.core.Tenant;
import graal.systems.core.catalog.EngineTable;
import graal.systems.core.catalog.TableSnapshot;
import graal.systems.core.catalog.TableStatistics;
import graal.systems.meta.CatalogSynchronization;
import graal.systems.meta.adapter.CatalogSyncRepositoryAdapter;
import graal.systems.meta.adapter.DatabaseRepositoryAdapter;
import graal.systems.meta.adapter.FieldRepositoryAdapter;
import graal.systems.meta.adapter.GlossaryRepositoryAdapter;
import graal.systems.meta.adapter.LayerRepositoryAdapter;
import graal.systems.meta.adapter.TableRepositoryAdapter;
import graal.systems.meta.adapter.TechnicalCatalogAdapter;
import graal.systems.security.rbac.RbacService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Security review of 2026-10-20:
 * <ul>
 *   <li>defect 3 — synchronization ADOPTS the layer with the technical name {@code iceberg} (and lineage the
 *       {@code lineage} layer): these names are now reserved to the platform at creation (400
 *       {@code LAYER_NAME_RESERVED});</li>
 *   <li>defect 4 — the report of a failed synchronization carried {@code e.getMessage()} of an
 *       internal exception, read back by {@code GET /layers/iceberg/synchronization}: now the generic code
 *       {@code SYNCHRONIZATION_FAILED}, the detail stays in the server log.</li>
 * </ul>
 */
class CatalogPlatformLayersTest {

    static final Instant NOW = Instant.parse("2026-10-20T12:00:00Z");

    final Tenant tenant = new Tenant();
    LayerRepositoryAdapter layers;
    RbacService rbac;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        this.tenant.setId("t-a");
        this.layers = mock(LayerRepositoryAdapter.class);
        this.rbac = mock(RbacService.class);
        when(this.rbac.doIfPermission(any(Tenant.class), anyString(), anyString(), anyString(), any(Mono.class)))
                .thenAnswer(inv -> inv.getArgument(4));
        when(this.rbac.assignForCurrentUser(any(), anyString(), anyString(), anyString())).thenReturn(Mono.empty());
        when(this.layers.createLayer(any(), any())).thenAnswer(inv -> Mono.just(inv.getArgument(1)));
    }

    MetaManager meta() {
        return new MetaManager(this.layers, mock(DatabaseRepositoryAdapter.class), mock(TableRepositoryAdapter.class), mock(FieldRepositoryAdapter.class),
                () -> NOW, this.rbac, mock(GlossaryRepositoryAdapter.class));
    }

    static Layer layer(String technicalName) {
        Layer l = new Layer();
        l.setName("ma layer");
        l.setTechnicalName(technicalName);
        l.setDescription("d");
        return l;
    }

    @Test
    @DisplayName("REFUSAL: a user does not create a layer with the technical name iceberg or lineage (case and spaces included) → 400 LAYER_NAME_RESERVED, nothing written")
    void reservedNamesAreRefusedToUsers() {
        when(this.rbac.isPlatformAdministrator()).thenReturn(Mono.just(false));
        for (String name : new String[]{"iceberg", "lineage", " Iceberg ", "LINEAGE"}) {
            assertThatThrownBy(() -> meta().createLayer(this.tenant, layer(name)).block(Duration.ofSeconds(5)))
                    .as(name)
                    .isInstanceOf(InternalException.class)
                    .hasMessageContaining("LAYER_NAME_RESERVED");
        }
        verify(this.layers, never()).createLayer(any(), any());
        // another name passes, and its creator receives Catalog Owner
        assertThat(meta().createLayer(this.tenant, layer("ventes")).block(Duration.ofSeconds(5))).isNotNull();
        verify(this.layers).createLayer(eq(this.tenant), any());
    }

    @Test
    @DisplayName("the platform (InternalCall bridge, platform administrator) creates the reserved layers")
    void platformCreatesReservedLayers() {
        when(this.rbac.isPlatformAdministrator()).thenReturn(Mono.just(true));
        Layer created = meta().createLayer(this.tenant, layer("lineage")).block(Duration.ofSeconds(5));
        assertThat(created).isNotNull();
        assertThat(created.getTechnicalName()).isEqualTo("lineage");
    }

    @Test
    @DisplayName("the permission first: without /catalog/create, the permission refusal, not the reserved name")
    @SuppressWarnings("unchecked")
    void rightBeforeName() {
        when(this.rbac.doIfPermission(any(Tenant.class), anyString(), anyString(), anyString(), any(Mono.class)))
                .thenReturn(Mono.error(new IllegalStateException("UNAUTHORIZED")));
        assertThatThrownBy(() -> meta().createLayer(this.tenant, layer("iceberg")).block(Duration.ofSeconds(5)))
                .hasMessageContaining("UNAUTHORIZED");
        verify(this.rbac, never()).isPlatformAdministrator();
    }

    // --- defect 4 ------------------------------------------------------------------------------------

    static final String SECRET_DETAIL = "jdbc:postgresql://iceberg-catalog-primary.graal.svc:5432/iceberg?user=graal s3://graal-iceberg/t_t_a";

    /** A technical catalog whose listing fails with an internal message. */
    static final class FailingEngine implements TechnicalCatalogAdapter {
        @Override
        public boolean enabled() {
            return true;
        }

        @Override
        public String engineCatalog() {
            return "iceberg";
        }

        @Override
        public String namespace(Tenant tenant) {
            return "t_t_a";
        }

        @Override
        public Flux<EngineTable> listTables(Tenant tenant, int max) {
            return Flux.error(new IllegalStateException(SECRET_DETAIL));
        }

        @Override
        public Mono<EngineTable> loadTable(Tenant tenant, String namespace, String name) {
            return Mono.empty();
        }

        @Override
        public Flux<TableSnapshot> snapshots(Tenant tenant, String namespace, String name, int limit) {
            return Flux.empty();
        }

        @Override
        public Mono<TableStatistics> statistics(Tenant tenant, String namespace, String name) {
            return Mono.empty();
        }
    }

    @Test
    @DisplayName("default 4: a failing synchronization returns and stores SYNCHRONIZATION_FAILED, never the exception message; an old report read back is cleaned")
    void failedSynchronizationCarriesGenericCode() {
        CatalogSyncRepositoryAdapter state = mock(CatalogSyncRepositoryAdapter.class);
        when(state.tryLease(any(), anyString(), anyString(), anyString(), any())).thenReturn(Mono.just(true));
        ArgumentCaptor<CatalogSynchronization> stored = ArgumentCaptor.forClass(CatalogSynchronization.class);
        when(state.release(any(), anyString(), anyString(), stored.capture())).thenReturn(Mono.just(false));
        DefaultListableBeanFactory factory = new DefaultListableBeanFactory();
        factory.registerSingleton("engine", new FailingEngine());
        CatalogSyncManager sync = new CatalogSyncManager(factory.getBeanProvider(TechnicalCatalogAdapter.class), this.layers,
                mock(DatabaseRepositoryAdapter.class), mock(TableRepositoryAdapter.class), mock(FieldRepositoryAdapter.class), state, this.rbac, () -> NOW);

        CatalogSynchronization report = sync.reconcile(this.tenant, CatalogSynchronization.MANUAL).block(Duration.ofSeconds(5));
        assertThat(report).isNotNull();
        assertThat(report.status()).isEqualTo(CatalogSynchronization.FAILED);
        assertThat(report.error()).isEqualTo("SYNCHRONIZATION_FAILED");
        assertThat(stored.getValue().error()).as("what is kept in the database").isEqualTo("SYNCHRONIZATION_FAILED");
        assertThat(String.valueOf(report)).doesNotContain("jdbc:").doesNotContain("s3://");

        // a report written BEFORE the fix (raw message in the database) comes out cleaned by GET …/synchronization
        Layer iceberg = layer("iceberg");
        iceberg.setId("layer-iceberg");
        when(this.layers.findLayerByIdOrName(this.tenant, "iceberg")).thenReturn(Mono.just(iceberg));
        when(state.last(this.tenant, "iceberg")).thenReturn(Mono.just(new CatalogSynchronization("iceberg", CatalogSynchronization.FAILED,
                CatalogSynchronization.SCHEDULE, NOW, NOW, 0, 0, 0, 0, 0, 0, false, SECRET_DETAIL)));
        CatalogSynchronization last = sync.lastSynchronization(this.tenant, "iceberg").block(Duration.ofSeconds(5));
        assertThat(last).isNotNull();
        assertThat(last.error()).isEqualTo("SYNCHRONIZATION_FAILED");
        assertThat(last.status()).isEqualTo(CatalogSynchronization.FAILED);
        assertThat(last.started()).isEqualTo(NOW);
    }
}
