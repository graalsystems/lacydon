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
 * Revue de sécurité du 2026-10-20 :
 * <ul>
 *   <li>défaut 3 — la synchronisation ADOPTE la couche de nom technique {@code iceberg} (et le lignage la
 *       couche {@code lineage}) : ces noms sont désormais réservés à la plateforme à la création (400
 *       {@code LAYER_NAME_RESERVED}) ;</li>
 *   <li>défaut 4 — le compte rendu d'une synchronisation en échec portait {@code e.getMessage()} d'une
 *       exception interne, relu par {@code GET /layers/iceberg/synchronization} : désormais le code générique
 *       {@code SYNCHRONIZATION_FAILED}, le détail reste au journal du serveur.</li>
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
        l.setName("ma couche");
        l.setTechnicalName(technicalName);
        l.setDescription("d");
        return l;
    }

    @Test
    @DisplayName("REFUS : un utilisateur ne crée pas une couche de nom technique iceberg ou lineage (casse et espaces compris) → 400 LAYER_NAME_RESERVED, rien écrit")
    void reservedNamesAreRefusedToUsers() {
        when(this.rbac.isPlatformAdministrator()).thenReturn(Mono.just(false));
        for (String name : new String[]{"iceberg", "lineage", " Iceberg ", "LINEAGE"}) {
            assertThatThrownBy(() -> meta().createLayer(this.tenant, layer(name)).block(Duration.ofSeconds(5)))
                    .as(name)
                    .isInstanceOf(InternalException.class)
                    .hasMessageContaining("LAYER_NAME_RESERVED");
        }
        verify(this.layers, never()).createLayer(any(), any());
        // un autre nom passe, et son créateur reçoit le Catalog Owner
        assertThat(meta().createLayer(this.tenant, layer("ventes")).block(Duration.ofSeconds(5))).isNotNull();
        verify(this.layers).createLayer(eq(this.tenant), any());
    }

    @Test
    @DisplayName("la plateforme (pont InternalCall, administrateur de la plateforme) crée les couches réservées")
    void platformCreatesReservedLayers() {
        when(this.rbac.isPlatformAdministrator()).thenReturn(Mono.just(true));
        Layer created = meta().createLayer(this.tenant, layer("lineage")).block(Duration.ofSeconds(5));
        assertThat(created).isNotNull();
        assertThat(created.getTechnicalName()).isEqualTo("lineage");
    }

    @Test
    @DisplayName("le droit d'abord : sans /catalog/create, le refus de droit, pas le nom réservé")
    @SuppressWarnings("unchecked")
    void rightBeforeName() {
        when(this.rbac.doIfPermission(any(Tenant.class), anyString(), anyString(), anyString(), any(Mono.class)))
                .thenReturn(Mono.error(new IllegalStateException("UNAUTHORIZED")));
        assertThatThrownBy(() -> meta().createLayer(this.tenant, layer("iceberg")).block(Duration.ofSeconds(5)))
                .hasMessageContaining("UNAUTHORIZED");
        verify(this.rbac, never()).isPlatformAdministrator();
    }

    // --- défaut 4 ------------------------------------------------------------------------------------

    static final String SECRET_DETAIL = "jdbc:postgresql://iceberg-catalog-primary.graal.svc:5432/iceberg?user=graal s3://graal-iceberg/t_t_a";

    /** Un catalogue technique dont la liste échoue avec un message interne. */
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
    @DisplayName("défaut 4 : une synchronisation en échec rend et stocke SYNCHRONIZATION_FAILED, jamais le message de l'exception ; un ancien compte rendu relu est nettoyé")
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
        assertThat(stored.getValue().error()).as("ce qui est gardé en base").isEqualTo("SYNCHRONIZATION_FAILED");
        assertThat(String.valueOf(report)).doesNotContain("jdbc:").doesNotContain("s3://");

        // un compte rendu écrit AVANT le correctif (message brut en base) sort nettoyé par GET …/synchronization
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
