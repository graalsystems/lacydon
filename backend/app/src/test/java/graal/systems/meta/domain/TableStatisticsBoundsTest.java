package graal.systems.meta.domain;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Database;
import graal.systems.core.InternalException;
import graal.systems.core.Layer;
import graal.systems.core.Table;
import graal.systems.core.Tenant;
import graal.systems.core.catalog.EngineTable;
import graal.systems.core.catalog.TableEngine;
import graal.systems.core.catalog.TablePreview;
import graal.systems.core.catalog.TableSnapshot;
import graal.systems.core.catalog.TableStatistics;
import graal.systems.meta.adapter.TablePreviewAdapter;
import graal.systems.meta.adapter.TechnicalCatalogAdapter;
import graal.systems.security.rbac.RbacService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Revue de sécurité du 2026-10-20, défaut 1 : {@code GET …/tables/{t}/statistics} rendait le min et le max
 * RÉELS des colonnes (des valeurs de la table) au seul droit {@code /catalog/read}, alors que l'aperçu des
 * lignes exige en plus {@code /datawarehouse/read}. Désormais les bornes suivent le droit de l'aperçu
 * (sous l'identité de l'appelant, {@link TablePreviewAdapter#allowsPreview}) ; les compteurs restent
 * visibles. Défaut 5 : la référence moteur est aussi vérifiée sur son CATALOGUE.
 */
class TableStatisticsBoundsTest {

    final Tenant tenant = new Tenant();
    final Layer layer = new Layer();
    final Database database = new Database();
    final Table table = new Table();
    final AtomicInteger engineReads = new AtomicInteger();
    RbacService rbac;

    static TableStatistics stats() {
        TableStatistics.ColumnStatistics region = new TableStatistics.ColumnStatistics("region", 2, 15L, 1L, null, 7L, "Amiens", "Toulon", 50L);
        TableStatistics.ColumnStatistics montant = new TableStatistics.ColumnStatistics("montant", 3, 15L, 0L, null, null, "1.50", "99.90", 80L);
        return new TableStatistics("42", 15L, 2L, 0L, 2000L, List.of(), List.of(), List.of(region, montant), 2, true,
                Instant.parse("2026-10-20T10:00:00Z"));
    }

    /** Le catalogue technique du locataire : namespace t_t_a, catalogue iceberg. */
    final class Engine implements TechnicalCatalogAdapter {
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
            return Flux.empty();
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
            return Mono.fromSupplier(() -> {
                TableStatisticsBoundsTest.this.engineReads.incrementAndGet();
                return stats();
            });
        }
    }

    /** Un adaptateur d'aperçu qui répond {@code allowed} au droit de l'appelant (null : erreur). */
    static TablePreviewAdapter previews(Boolean allowed) {
        return new TablePreviewAdapter() {
            @Override
            public Mono<TablePreview> preview(Tenant tenant, TableEngine engine, int limit) {
                return Mono.error(new AssertionError("les statistiques ne lancent jamais d'aperçu"));
            }

            @Override
            public Mono<Boolean> allowsPreview(Tenant tenant) {
                return allowed == null ? Mono.error(new IllegalStateException("entrepôt illisible")) : Mono.just(allowed);
            }
        };
    }

    TableInsightsManager manager(TablePreviewAdapter previews) {
        DefaultListableBeanFactory factory = new DefaultListableBeanFactory();
        factory.registerSingleton("engine", new Engine());
        if (previews != null) {
            factory.registerSingleton("previews", previews);
        }
        return new TableInsightsManager(factory.getBeanProvider(TechnicalCatalogAdapter.class), factory.getBeanProvider(TablePreviewAdapter.class), this.rbac);
    }

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        this.tenant.setId("t-a");
        this.layer.setId("layer-1");
        this.database.setId("db-1");
        this.table.setId("table-1");
        this.table.setTechnicalName("ventes");
        this.table.setEngine(new TableEngine("iceberg", "t_t_a", "ventes"));
        this.rbac = mock(RbacService.class);
        // /catalog/read sur la couche : accordé (le lecteur du catalogue)
        when(this.rbac.doIfPermission(any(Tenant.class), anyString(), anyString(), anyString(), any(Mono.class)))
                .thenAnswer(inv -> inv.getArgument(4));
    }

    TableStatistics.ColumnStatistics region(TableStatistics s) {
        return s.columns().stream().filter(c -> c.name().equals("region")).findFirst().orElseThrow();
    }

    @Test
    @DisplayName("REFUS : lecteur du catalogue SANS droit sur l'entrepôt → min et max absents (aussi du JSON), compteurs gardés")
    void catalogReaderWithoutWarehouseRightGetsNoBounds() {
        TableStatistics s = manager(previews(false)).statistics(this.tenant, this.layer, this.database, this.table).block(Duration.ofSeconds(5));
        assertThat(s).isNotNull();
        assertThat(s.columns()).allSatisfy(c -> {
            assertThat(c.min()).isNull();
            assertThat(c.max()).isNull();
        });
        assertThat(s.recordCount()).isEqualTo(15L);
        assertThat(s.fileCount()).isEqualTo(2L);
        assertThat(region(s).nullCount()).isEqualTo(1L);
        assertThat(region(s).valueCount()).isEqualTo(15L);
        assertThat(region(s).distinctCount()).isEqualTo(7L);
        assertThat(region(s).sizeBytes()).isEqualTo(50L);
        String json = JsonMapper.builder().build().writeValueAsString(s);
        assertThat(json).doesNotContain("\"min\"").doesNotContain("\"max\"").doesNotContain("Amiens").doesNotContain("Toulon")
                .contains("\"null_count\":1");
    }

    @Test
    @DisplayName("AUTORISÉ : lecteur du catalogue AVEC le droit de l'aperçu → min et max réels")
    void warehouseReaderGetsBounds() {
        TableStatistics s = manager(previews(true)).statistics(this.tenant, this.layer, this.database, this.table).block(Duration.ofSeconds(5));
        assertThat(s).isNotNull();
        assertThat(region(s).min()).isEqualTo("Amiens");
        assertThat(region(s).max()).isEqualTo("Toulon");
        assertThat(s.columns().get(1).min()).isEqualTo("1.50");
    }

    @Test
    @DisplayName("fermé par défaut : pas d'adaptateur d'aperçu, ou une erreur en vérifiant le droit → pas de bornes")
    void closedByDefault() {
        TableStatistics none = manager(null).statistics(this.tenant, this.layer, this.database, this.table).block(Duration.ofSeconds(5));
        assertThat(none).isNotNull();
        assertThat(region(none).min()).isNull();
        TableStatistics failing = manager(previews(null)).statistics(this.tenant, this.layer, this.database, this.table).block(Duration.ofSeconds(5));
        assertThat(failing).isNotNull();
        assertThat(region(failing).max()).isNull();
        assertThat(region(failing).nullCount()).isEqualTo(1L);
    }

    @Test
    @DisplayName("défaut 5 : une référence moteur d'un AUTRE catalogue que celui de la plateforme ne se lit pas (400 TABLE_WITHOUT_ENGINE)")
    void foreignEngineCatalogIsRefused() {
        this.table.setEngine(new TableEngine("autre_catalogue", "t_t_a", "ventes"));
        assertThatThrownBy(() -> manager(previews(true)).statistics(this.tenant, this.layer, this.database, this.table).block(Duration.ofSeconds(5)))
                .isInstanceOf(InternalException.class)
                .hasMessageContaining("TABLE_WITHOUT_ENGINE");
        assertThat(this.engineReads).hasValue(0);
        // le namespace d'un autre locataire, comme avant
        this.table.setEngine(new TableEngine("iceberg", "t_autre", "ventes"));
        assertThatThrownBy(() -> manager(previews(true)).statistics(this.tenant, this.layer, this.database, this.table).block(Duration.ofSeconds(5)))
                .isInstanceOf(InternalException.class);
        assertThat(this.engineReads).hasValue(0);
    }
}
