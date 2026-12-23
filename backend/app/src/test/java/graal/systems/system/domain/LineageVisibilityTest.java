package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.core.date.InstantFactory;
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.RbacService;
import graal.systems.system.LineageDataset;
import graal.systems.system.LineageGraph;
import graal.systems.system.adapter.LineageRepositoryAdapter;
import graal.systems.system.adapter.MetaRepositoryAdapter;
import graal.systems.system.port.JobManagerInputPort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Lineage permissions aligned with those of the catalog (2026-10-19): {@code /catalog/read} on the
 * tenant sees everything; on the {@code lineage} layer only, only the datasets LISTED in the catalog
 * in that layer (sources never listed remain hidden, with their edges and columns);
 * neither of the two: refusal.
 */
class LineageVisibilityTest {

    Tenant tenant;
    LineageRepositoryAdapter repository;
    MetaRepositoryAdapter catalog;
    RbacService rbac;
    LineageManager manager;

    static LineageDataset dataset(String namespace, String name) {
        LineageDataset d = new LineageDataset();
        d.setNamespace(namespace);
        d.setName(name);
        return d;
    }

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        this.tenant = new Tenant();
        this.tenant.setId("t-a");
        this.repository = mock(LineageRepositoryAdapter.class);
        this.catalog = mock(MetaRepositoryAdapter.class);
        this.rbac = mock(RbacService.class);
        InstantFactory now = java.time.Instant::now;
        this.manager = new LineageManager(this.repository, this.catalog, mock(ObjectProvider.class), this.rbac, now);
        when(this.repository.findDatasets(any(), any(), anyInt())).thenReturn(Flux.just(
                dataset("s3://energie", "curated/ventes"), dataset("postgres://db:5432", "public.orders")));
        when(this.catalog.catalogLayer(this.tenant, "lineage"))
                .thenReturn(Mono.just(new MetaRepositoryAdapter.CatalogLayerView("layer-lineage", Set.of("s3://energie|curated/ventes"))));
        // explicit refusal when no permission
        when(this.rbac.doIfPermission(any(Tenant.class), anyString(), anyString(), anyString(), any(Mono.class)))
                .thenReturn(Mono.error(new IllegalStateException("UNAUTHORIZED")));
    }

    @Test
    @DisplayName("tenant reader: all datasets")
    void tenantWideSeesAll() {
        when(this.rbac.hasPermission(this.tenant, CommonActions.CATALOG, "t-a", CommonActions.CATALOG_READ)).thenReturn(Mono.just(true));
        List<LineageDataset> all = this.manager.findDatasets(this.tenant, null, 50).collectList().block(Duration.ofSeconds(5));
        assertThat(all).hasSize(2);
    }

    @Test
    @DisplayName("reader of the lineage layer only: the datasets registered in the catalog, not the sources")
    void layerReaderSeesCatalogedOnly() {
        when(this.rbac.hasPermission(this.tenant, CommonActions.CATALOG, "t-a", CommonActions.CATALOG_READ)).thenReturn(Mono.just(false));
        when(this.rbac.hasPermission(this.tenant, CommonActions.CATALOG, "layer-lineage", CommonActions.CATALOG_READ)).thenReturn(Mono.just(true));
        List<LineageDataset> visible = this.manager.findDatasets(this.tenant, null, 50).collectList().block(Duration.ofSeconds(5));
        assertThat(visible).extracting(LineageDataset::getName).containsExactly("curated/ventes");

        LineageGraph graph = new LineageGraph();
        graph.getNodes().add(new LineageGraph.Node("dataset:s3://energie|curated/ventes", "dataset", "s3://energie", "curated/ventes", null, null));
        graph.getNodes().add(new LineageGraph.Node("dataset:postgres://db:5432|public.orders", "dataset", "postgres://db:5432", "public.orders", null, null));
        graph.getNodes().add(new LineageGraph.Node("job:j1", "job", null, "j1", null, null));
        graph.getEdges().add(new LineageGraph.Edge("dataset:postgres://db:5432|public.orders", "job:j1"));
        graph.getEdges().add(new LineageGraph.Edge("job:j1", "dataset:s3://energie|curated/ventes"));
        graph.getColumns().add(new LineageGraph.ColumnEdge("dataset:postgres://db:5432|public.orders", "amount",
                "dataset:s3://energie|curated/ventes", "total", "AGGREGATION"));
        LineageGraph hidden = LineageManager.hide(graph, new LineageManager.Visibility(false, Set.of("s3://energie|curated/ventes")));
        assertThat(hidden.getNodes()).extracting(LineageGraph.Node::getId).containsExactly("dataset:s3://energie|curated/ventes", "job:j1");
        assertThat(hidden.getEdges()).hasSize(1);
        assertThat(hidden.getColumns()).isEmpty();

        // the graph of a hidden source: nothing (404 at the handler), no leak
        assertThat(this.manager.findGraph(this.tenant, "postgres://db:5432", "public.orders", 2).blockOptional(Duration.ofSeconds(5))).isEmpty();
    }

    @Test
    @DisplayName("partial visibility: the traversal does not cross a hidden dataset, no job reached through it leaks")
    void partialVisibilityDoesNotWalkThroughHiddenDatasets() {
        when(this.rbac.hasPermission(this.tenant, CommonActions.CATALOG, "t-a", CommonActions.CATALOG_READ)).thenReturn(Mono.just(false));
        when(this.rbac.hasPermission(this.tenant, CommonActions.CATALOG, "layer-lineage", CommonActions.CATALOG_READ)).thenReturn(Mono.just(true));
        String visible = "dataset:s3://energie|curated/ventes";
        String hidden = "dataset:postgres://db:5432|public.orders";
        when(this.repository.findDataset(this.tenant, "s3://energie", "curated/ventes")).thenReturn(Mono.just(dataset("s3://energie", "curated/ventes")));
        when(this.repository.findDataset(this.tenant, "postgres://db:5432", "public.orders"))
                .thenReturn(Mono.just(dataset("postgres://db:5432", "public.orders")));
        // V <- j1 <- H <- j2 (j2 only touches the hidden source H)
        when(this.repository.findEdges(this.tenant, "s3://energie", "curated/ventes")).thenReturn(Flux.just(new LineageGraph.Edge("job:j1", visible)));
        when(this.repository.findJobEdges(this.tenant, "j1")).thenReturn(Flux.just(new LineageGraph.Edge(hidden, "job:j1"), new LineageGraph.Edge("job:j1", visible)));
        when(this.repository.findEdges(this.tenant, "postgres://db:5432", "public.orders")).thenReturn(Flux.just(new LineageGraph.Edge(hidden, "job:j2")));
        when(this.repository.findJobEdges(this.tenant, "j2")).thenReturn(Flux.just(new LineageGraph.Edge(hidden, "job:j2")));
        when(this.repository.findJobNode(this.tenant, "j1")).thenReturn(Mono.just(new LineageGraph.Node("job:j1", "job", null, "j1", "p-visible", null)));
        when(this.repository.findJobNode(this.tenant, "j2")).thenReturn(Mono.just(new LineageGraph.Node("job:j2", "job", null, "secret-job", "p-secret", null)));
        when(this.repository.findColumns(any(), any())).thenReturn(Flux.empty());

        LineageGraph graph = this.manager.findGraph(this.tenant, "s3://energie", "curated/ventes", 5).block(Duration.ofSeconds(5));

        assertThat(graph).isNotNull();
        assertThat(graph.getNodes()).extracting(LineageGraph.Node::getId).containsExactly(visible, "job:j1");
        assertThat(graph.getNodes()).extracting(LineageGraph.Node::getProjectId).doesNotContain("p-secret");
        assertThat(graph.getEdges()).extracting(LineageGraph.Edge::getFrom).doesNotContain(hidden);
        // the hidden dataset is not even expanded: its job is never read
        org.mockito.Mockito.verify(this.repository, org.mockito.Mockito.never()).findEdges(this.tenant, "postgres://db:5432", "public.orders");
        org.mockito.Mockito.verify(this.repository, org.mockito.Mockito.never()).findJobNode(this.tenant, "j2");

        // second line: hide() removes a job that no longer has any visible edge
        LineageGraph raw = new LineageGraph();
        raw.getNodes().add(new LineageGraph.Node(visible, "dataset", "s3://energie", "curated/ventes", null, null));
        raw.getNodes().add(new LineageGraph.Node(hidden, "dataset", "postgres://db:5432", "public.orders", null, null));
        raw.getNodes().add(new LineageGraph.Node("job:j2", "job", null, "secret-job", "p-secret", null));
        raw.getEdges().add(new LineageGraph.Edge(hidden, "job:j2"));
        LineageGraph cleaned = LineageManager.hide(raw, new LineageManager.Visibility(false, Set.of("s3://energie|curated/ventes")));
        assertThat(cleaned.getNodes()).extracting(LineageGraph.Node::getId).containsExactly(visible);
        assertThat(cleaned.getEdges()).isEmpty();
    }

    @Test
    @DisplayName("tenant reader: the traversal remains complete")
    void tenantWideWalksEverything() {
        when(this.rbac.hasPermission(this.tenant, CommonActions.CATALOG, "t-a", CommonActions.CATALOG_READ)).thenReturn(Mono.just(true));
        String visible = "dataset:s3://energie|curated/ventes";
        String source = "dataset:postgres://db:5432|public.orders";
        when(this.repository.findDataset(this.tenant, "s3://energie", "curated/ventes")).thenReturn(Mono.just(dataset("s3://energie", "curated/ventes")));
        when(this.repository.findDataset(this.tenant, "postgres://db:5432", "public.orders"))
                .thenReturn(Mono.just(dataset("postgres://db:5432", "public.orders")));
        when(this.repository.findEdges(this.tenant, "s3://energie", "curated/ventes")).thenReturn(Flux.just(new LineageGraph.Edge("job:j1", visible)));
        when(this.repository.findJobEdges(this.tenant, "j1")).thenReturn(Flux.just(new LineageGraph.Edge(source, "job:j1"), new LineageGraph.Edge("job:j1", visible)));
        when(this.repository.findEdges(this.tenant, "postgres://db:5432", "public.orders")).thenReturn(Flux.just(new LineageGraph.Edge(source, "job:j2")));
        when(this.repository.findJobEdges(this.tenant, "j2")).thenReturn(Flux.just(new LineageGraph.Edge(source, "job:j2")));
        when(this.repository.findJobNode(this.tenant, "j1")).thenReturn(Mono.just(new LineageGraph.Node("job:j1", "job", null, "j1", "p1", null)));
        when(this.repository.findJobNode(this.tenant, "j2")).thenReturn(Mono.just(new LineageGraph.Node("job:j2", "job", null, "j2", "p2", null)));
        when(this.repository.findColumns(any(), any())).thenReturn(Flux.empty());

        LineageGraph graph = this.manager.findGraph(this.tenant, "s3://energie", "curated/ventes", 5).block(Duration.ofSeconds(5));

        assertThat(graph).isNotNull();
        assertThat(graph.getNodes()).extracting(LineageGraph.Node::getId).containsExactlyInAnyOrder(visible, "job:j1", source, "job:j2");
    }

    @Test
    @DisplayName("neither the tenant nor the layer: refused")
    void nobodyIsRefused() {
        when(this.rbac.hasPermission(any(Tenant.class), eq(CommonActions.CATALOG), anyString(), eq(CommonActions.CATALOG_READ))).thenReturn(Mono.just(false));
        assertThatThrownBy(() -> this.manager.findDatasets(this.tenant, null, 50).collectList().block(Duration.ofSeconds(5)))
                .hasMessageContaining("UNAUTHORIZED");
    }
}
