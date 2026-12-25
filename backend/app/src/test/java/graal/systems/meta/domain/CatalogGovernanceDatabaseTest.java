package graal.systems.meta.domain;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Database;
import graal.systems.core.Field;
import graal.systems.core.Layer;
import graal.systems.core.Table;
import graal.systems.core.Tenant;
import graal.systems.core.catalog.CatalogPrincipal;
import graal.systems.core.catalog.EngineColumn;
import graal.systems.core.catalog.EngineTable;
import graal.systems.core.catalog.GlossaryTermRef;
import graal.systems.core.catalog.TableCertification;
import graal.systems.core.catalog.TableSnapshot;
import graal.systems.core.catalog.TableStatistics;
import graal.systems.core.date.InstantFactory;
import graal.systems.jdbc.cluster.ReplicaTestDatabase;
import graal.systems.meta.CatalogSynchronization;
import graal.systems.meta.GlossaryTerm;
import graal.systems.meta.TableSearchFacets;
import graal.systems.meta.TableSearchQuery;
import graal.systems.meta.TableSearchResult;
import graal.systems.meta.adapter.TechnicalCatalogAdapter;
import graal.systems.meta.jdbc.R2DbcCatalogSyncRepositoryAdapterImpl;
import graal.systems.meta.jdbc.R2DbcDatabaseRepositoryAdapterImpl;
import graal.systems.meta.jdbc.R2DbcFieldRepositoryAdapterImpl;
import graal.systems.meta.jdbc.R2DbcGlossaryRepositoryAdapterImpl;
import graal.systems.meta.jdbc.R2DbcLayerRepositoryAdapterImpl;
import graal.systems.meta.jdbc.R2DbcTableRepositoryAdapterImpl;
import graal.systems.meta.json.CoreJacksonConfigurer;
import graal.systems.security.rbac.RbacService;
import io.r2dbc.spi.ConnectionFactories;
import io.r2dbc.spi.ConnectionFactory;
import liquibase.integration.spring.SpringLiquibase;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.r2dbc.core.DatabaseClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The governance layer against a REAL PostgreSQL (2026-10-19): the {@code s_meta} changelog played as
 * in production (foreign keys, link tables, full-text and trigram indexes, policy view),
 * the R2DBC repositories, and synchronization with a simulated technical catalog.
 *
 * <p>What these cases prove:</p>
 * <ul>
 *   <li>search applies the permission filter BEFORE the limit (the previous defect: the limit then the
 *       filter, hence a truncated list for a reader with partial permissions); facets counted on the
 *       readable layers only; search by tag, term, column;</li>
 *   <li>synchronization creates, updates (normalized types), marks a vanished table and column
 *       {@code dropped} without touching their governance, marks nothing when the list is truncated, and does
 *       not create an empty layer;</li>
 *   <li>the lease: only one replica at a time, the concurrent request is replayed;</li>
 *   <li>cascades: deleting a layer takes databases, tables, fields and links with it.</li>
 * </ul>
 * <p>Database: {@link ReplicaTestDatabase} (Testcontainers, or {@code GRAAL_TEST_POSTGRES_URL}).</p>
 */
class CatalogGovernanceDatabaseTest {

    static DatabaseClient client;
    static R2DbcLayerRepositoryAdapterImpl layers;
    static R2DbcDatabaseRepositoryAdapterImpl databases;
    static R2DbcTableRepositoryAdapterImpl tables;
    static R2DbcFieldRepositoryAdapterImpl fields;
    static R2DbcGlossaryRepositoryAdapterImpl glossary;
    static R2DbcCatalogSyncRepositoryAdapterImpl state;
    static javax.sql.DataSource dataSource;

    static final InstantFactory NOW = () -> Instant.now().truncatedTo(ChronoUnit.MILLIS);

    Tenant tenant;

    @BeforeAll
    static void base() throws Exception {
        ReplicaTestDatabase db = ReplicaTestDatabase.create("catalogue_governance");
        dataSource = db.dataSource();
        Connection first = null;
        for (int attempt = 1; first == null; attempt++) {
            try {
                first = dataSource.getConnection();
            } catch (java.sql.SQLException e) {
                if (attempt >= 30) {
                    throw e;
                }
                Thread.sleep(1000);
            }
        }
        try (Connection c = first; Statement s = c.createStatement()) {
            s.execute("CREATE SCHEMA IF NOT EXISTS s_meta");
        }
        SpringLiquibase liquibase = new SpringLiquibase();
        liquibase.setResourceLoader(new DefaultResourceLoader());
        liquibase.setDataSource(dataSource);
        liquibase.setChangeLog("classpath:/db/changelog/db.changelog-meta-master.xml");
        liquibase.setDefaultSchema("s_meta");
        liquibase.setLiquibaseSchema("s_meta");
        liquibase.setContexts("graal");
        liquibase.afterPropertiesSet();

        ConnectionFactory factory = ConnectionFactories.get(db.r2dbcUrl.replaceFirst("//", "//" + db.user + ":" + db.password + "@"));
        client = DatabaseClient.create(factory);
        JsonMapper.Builder builder = JsonMapper.builder();
        CoreJacksonConfigurer.configure(builder);
        JsonMapper mapper = builder.build();
        layers = new R2DbcLayerRepositoryAdapterImpl(client, mapper);
        databases = new R2DbcDatabaseRepositoryAdapterImpl(client, mapper);
        tables = new R2DbcTableRepositoryAdapterImpl(client, mapper);
        fields = new R2DbcFieldRepositoryAdapterImpl(client, mapper);
        glossary = new R2DbcGlossaryRepositoryAdapterImpl(client, mapper);
        state = new R2DbcCatalogSyncRepositoryAdapterImpl(client, mapper);
    }

    @BeforeEach
    void tenant() {
        this.tenant = new Tenant();
        this.tenant.setId("gov-" + UUID.randomUUID().toString().substring(0, 8));
    }

    static <T> T block(Mono<T> mono) {
        return mono.block(Duration.ofSeconds(30));
    }

    static <T> List<T> block(Flux<T> flux) {
        return flux.collectList().block(Duration.ofSeconds(30));
    }

    Layer layer(String name) {
        Layer l = new Layer();
        l.setId(UUID.randomUUID().toString());
        l.setName(name);
        l.setTechnicalName(name);
        l.setDescription(name);
        l.setCreated(NOW.now());
        l.setUpdated(NOW.now());
        return block(layers.createLayer(this.tenant, l));
    }

    Database database(Layer layer, String name) {
        Database d = new Database();
        d.setId(UUID.randomUUID().toString());
        d.setName(name);
        d.setTechnicalName(name + "-" + layer.getTechnicalName());
        d.setCreated(NOW.now());
        d.setUpdated(NOW.now());
        return block(databases.createDatabase(this.tenant, layer, d));
    }

    Table table(Layer layer, Database database, String name, String description) {
        Table t = new Table();
        t.setId(UUID.randomUUID().toString());
        t.setName(name);
        t.setTechnicalName(name);
        t.setType("dataset");
        t.setDescription(description);
        t.setUri(URI.create("s3://bucket/" + name));
        t.setFormat("parquet");
        t.setCreated(NOW.now());
        t.setUpdated(NOW.now());
        return block(tables.createTable(this.tenant, layer, database, t));
    }

    Field field(Layer layer, Database database, Table table, String name, String classification) {
        Field f = new Field();
        f.setId(UUID.randomUUID().toString());
        f.setName(name);
        f.setTechnicalName(name);
        f.setType("string");
        f.setNullable(true);
        f.setClassification(classification);
        f.setCreated(NOW.now());
        f.setUpdated(NOW.now());
        return block(fields.createField(this.tenant, layer, database, table, f));
    }

    static TableSearchQuery query(String search, List<String> layerIds) {
        return TableSearchQuery.text(search).withReadable(graal.systems.security.rbac.GrantedResources.of(layerIds));
    }

    // --- search ------------------------------------------------------------------------------------

    @Test
    @DisplayName("search: the permission filters BEFORE the limit — 3 readable tables out of 8, limit 3 → all 3")
    void rightsBeforeTheLimit() {
        Layer readable = layer("readable");
        Layer hidden = layer("cachee");
        Database dr = database(readable, "ventes");
        Database dh = database(hidden, "ventes");
        for (int i = 0; i < 5; i++) {
            // the most RECENT ones are hidden: with "limit then filter", they occupied the 3 slots
            table(hidden, dh, "orders_cachees_" + i, "orders");
        }
        for (int i = 0; i < 3; i++) {
            table(readable, dr, "orders_readable_" + i, "orders");
        }
        // the hidden tables are more recent than the readable ones
        block(client.sql("update s_meta.\"table\" set updated = now() + interval '1 hour' where tenant_id = :t and technical_name like 'orders_cachees_%'")
                .bind("t", this.tenant.getId()).fetch().rowsUpdated());
        List<TableSearchResult> found = block(tables.searchTables(this.tenant, query("orders", List.of(readable.getId())), 3));
        assertThat(found).extracting(TableSearchResult::getTable)
                .containsExactlyInAnyOrder("orders_readable_0", "orders_readable_1", "orders_readable_2");
        assertThat(found).allSatisfy(r -> assertThat(r.getLayerId()).isEqualTo(readable.getId()));
        // no readable layer: nothing, without even querying
        assertThat(block(tables.searchTables(this.tenant, query("orders", List.of()), 3))).isEmpty();
        // another tenant, same layers: nothing
        Tenant other = new Tenant();
        other.setId("gov-other-" + UUID.randomUUID().toString().substring(0, 6));
        assertThat(block(tables.searchTables(other, query("orders", List.of(readable.getId())), 10))).isEmpty();
    }

    @Test
    @DisplayName("search: by tag, glossary term, column name; facets counted over the readable layers; literal metacharacters")
    void searchByGovernanceAndFacets() {
        Layer l1 = layer("bronze");
        Layer l2 = layer("silver");
        Layer secret = layer("rh");
        Database d1 = database(l1, "crm");
        Database d2 = database(l2, "crm");
        Database ds = database(secret, "payroll");
        GlossaryTerm term = new GlossaryTerm();
        term.setId(UUID.randomUUID().toString());
        term.setName("Chiffre d'affaires");
        term.setSynonyms(List.of("CA"));
        term.setCreated(NOW.now());
        term.setUpdated(NOW.now());
        block(glossary.createTerm(this.tenant, term));

        Table clients = table(l1, d1, "clients", "the customers");
        clients.setTags(List.of("pii", "gold"));
        clients.setOwner(new CatalogPrincipal("user", "u-1"));
        clients.setCertification(new TableCertification("certified", null, "u-1", NOW.now()));
        clients.setGlossaryTerms(List.of(new GlossaryTermRef(term.getId(), null)));
        clients.setUpdated(NOW.now());
        block(tables.updateTable(this.tenant, l1, d1, clients));
        field(l1, d1, clients, "email_client", "pii");
        Table sales = table(l2, d2, "ventes_2026", "the sales");
        field(l2, d2, sales, "amount_ht", null);
        Table salaries = table(secret, ds, "salaires", "the salaries");
        salaries.setTags(List.of("pii"));
        salaries.setUpdated(NOW.now());
        block(tables.updateTable(this.tenant, secret, ds, salaries));
        List<String> readable = List.of(l1.getId(), l2.getId());

        assertThat(block(tables.searchTables(this.tenant, query("gold", readable), 10))).extracting(TableSearchResult::getTable).containsExactly("clients");
        assertThat(block(tables.searchTables(this.tenant, query("affaires", readable), 10))).extracting(TableSearchResult::getTable).containsExactly("clients");
        TableSearchResult byColumn = block(tables.searchTables(this.tenant, query("amount", readable), 10)).get(0);
        assertThat(byColumn.getTable()).isEqualTo("ventes_2026");
        assertThat(byColumn.getMatchedFields()).containsExactly("amount_ht");
        TableSearchQuery column = new TableSearchQuery("", null, null, null, null, null, null, null, "email", false, graal.systems.security.rbac.GrantedResources.of(readable));
        assertThat(block(tables.searchTables(this.tenant, column, 10))).extracting(TableSearchResult::getTable).containsExactly("clients");
        // metacharacters: "%" is searched as is, it does not mean "everything"
        assertThat(block(tables.searchTables(this.tenant, query("%", readable), 10))).isEmpty();

        TableSearchResult c = block(tables.searchTables(this.tenant, query("clients", readable), 10)).get(0);
        assertThat(c.getTags()).containsExactly("gold", "pii");
        assertThat(c.getOwner()).isEqualTo(new CatalogPrincipal("user", "u-1"));
        assertThat(c.getCertification()).isEqualTo("certified");
        assertThat(c.getClassifications()).containsExactly("pii");

        TableSearchFacets facets = block(tables.facets(this.tenant, query("", readable)));
        assertThat(facets.total()).isEqualTo(2);
        assertThat(facets.facets().get("layer")).extracting(TableSearchFacets.FacetCount::value).containsExactlyInAnyOrder("bronze", "silver");
        // "pii": 1 READABLE table (the payroll table, hidden, does not count)
        assertThat(facets.facets().get("tag")).contains(new TableSearchFacets.FacetCount("pii", 1));
        assertThat(facets.facets().get("certification")).containsExactlyInAnyOrder(
                new TableSearchFacets.FacetCount("certified", 1), new TableSearchFacets.FacetCount("none", 1));
        assertThat(facets.facets().get("owner")).containsExactly(new TableSearchFacets.FacetCount("user:u-1", 1));
        assertThat(facets.facets().get("classification")).containsExactly(new TableSearchFacets.FacetCount("pii", 1));

        TableSearchQuery tagged = new TableSearchQuery("", null, null, "pii", null, null, null, null, null, false, graal.systems.security.rbac.GrantedResources.of(readable));
        assertThat(block(tables.searchTables(this.tenant, tagged, 10))).extracting(TableSearchResult::getTable).containsExactly("clients");
        TableSearchQuery owner = new TableSearchQuery("", null, null, null, "user:u-1", null, null, null, null, false, graal.systems.security.rbac.GrantedResources.of(readable));
        assertThat(block(tables.facets(this.tenant, owner)).total()).isEqualTo(1);

        // read back: links and terms (with their names)
        Table reread = block(tables.findTableByIdOrName(this.tenant, l1, d1, "clients"));
        assertThat(reread.getGlossaryTerms()).containsExactly(new GlossaryTermRef(term.getId(), "Chiffre d'affaires"));
        assertThat(block(glossary.findAssets(this.tenant, term.getId()))).extracting(a -> a.table()).containsExactly("clients");
    }

    @Test
    @DisplayName("cascade: deleting a layer takes databases, tables, fields, tags and terms with it; deleting a term detaches it")
    void cascades() {
        Layer l = layer("disposable");
        Database d = database(l, "base");
        Table t = table(l, d, "t1", null);
        t.setTags(List.of("x"));
        t.setUpdated(NOW.now());
        block(tables.updateTable(this.tenant, l, d, t));
        field(l, d, t, "c1", "public");
        block(layers.deleteLayerByIdOrName(this.tenant, l.getId()));
        String counts = block(client.sql("""
                        select (select count(*) from s_meta.database where tenant_id = :t) || '/'
                            || (select count(*) from s_meta."table" where tenant_id = :t) || '/'
                            || (select count(*) from s_meta.field where tenant_id = :t) || '/'
                            || (select count(*) from s_meta.table_tag where tenant_id = :t) as n""")
                .bind("t", this.tenant.getId()).map((row, meta) -> row.get("n", String.class)).one());
        assertThat(counts).isEqualTo("0/0/0/0");
    }

    @Test
    @DisplayName("constraints: a classification outside the list is refused by the database")
    void classificationIsAClosedList() {
        Layer l = layer("cls");
        Database d = database(l, "b");
        Table t = table(l, d, "t", null);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> field(l, d, t, "c", "secret-defense"))
                .hasMessageContaining("ck_field_classification");
    }

    // --- synchronisation ----------------------------------------------------------------------------

    /** An in-memory technical catalog: what the engine would return. */
    static final class FakeEngine implements TechnicalCatalogAdapter {
        final List<EngineTable> tables = new CopyOnWriteArrayList<>();
        /** The whole list waits for it; one table never does. */
        volatile CompletableFuture<Void> listed = CompletableFuture.completedFuture(null);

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
            return "t_" + tenant.getId().replace('-', '_');
        }

        @Override
        public Flux<EngineTable> listTables(Tenant tenant, int max) {
            return Mono.fromFuture(() -> this.listed, true).thenMany(Flux.defer(() -> Flux.fromIterable(this.tables)).take(max));
        }

        @Override
        public Mono<EngineTable> loadTable(Tenant tenant, String namespace, String name) {
            return Flux.fromIterable(this.tables).filter(t -> t.name().equals(name)).next();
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

    static EngineTable engineTable(String ns, String name, String metadata, EngineColumn... columns) {
        return new EngineTable(ns, name, "s3://graal-iceberg/" + ns + "/" + name, "parquet", List.of(columns), 42L, Instant.parse("2026-10-19T10:00:00Z"),
                metadata, Map.of("write.format.default", "parquet"));
    }

    CatalogSyncManager manager(FakeEngine engine) {
        DefaultListableBeanFactory factory = new DefaultListableBeanFactory();
        factory.registerSingleton("engine", engine);
        return new CatalogSyncManager(factory.getBeanProvider(TechnicalCatalogAdapter.class), layers, databases, tables, fields, state,
                Mockito.mock(RbacService.class), NOW);
    }

    @Test
    @DisplayName("synchronization: creation, normalized types, update, vanished table and column marked dropped, governance kept")
    void synchronization() {
        FakeEngine engine = new FakeEngine();
        CatalogSyncManager sync = manager(engine);
        String ns = engine.namespace(this.tenant);

        // nothing in the engine, nothing in the catalog: no empty layer created
        CatalogSynchronization empty = block(sync.reconcile(this.tenant, CatalogSynchronization.SCHEDULE));
        assertThat(empty.status()).isEqualTo(CatalogSynchronization.COMPLETED);
        assertThat(block(layers.findLayers(this.tenant))).isEmpty();

        engine.tables.add(engineTable(ns, "ventes", "m1",
                new EngineColumn(1, "id", "long", "bigint", true, 0, null),
                new EngineColumn(2, "amount", "decimal(10,2)", "decimal(10,2)", false, 1, "en euros"),
                new EngineColumn(3, "region", "string", "varchar", false, 2, null)));
        engine.tables.add(engineTable(ns, "clients", "c1", new EngineColumn(1, "nom", "string", "varchar", false, 0, null)));
        CatalogSynchronization first = block(sync.reconcile(this.tenant, CatalogSynchronization.MANUAL));
        assertThat(first.tablesCreated()).isEqualTo(2);
        Layer iceberg = block(layers.findLayerByIdOrName(this.tenant, "iceberg"));
        Database database = block(databases.findDatabaseByIdOrName(this.tenant, iceberg, ns));
        Table sales = block(tables.findTableByIdOrName(this.tenant, iceberg, database, "ventes"));
        assertThat(sales.getQualifiedName()).isEqualTo("iceberg." + ns + ".ventes");
        assertThat(sales.getEngine().namespace()).isEqualTo(ns);
        assertThat(sales.getProperties()).containsEntry("write.format.default", "parquet");
        List<Field> columns = block(fields.findFields(this.tenant, iceberg, database, sales));
        assertThat(columns).extracting(Field::getTechnicalName).containsExactly("id", "amount", "region");
        assertThat(columns.get(1).getType()).isEqualTo("decimal(10,2)");
        assertThat(columns.get(1).getDescription()).isEqualTo("en euros");
        assertThat(columns.get(0).getTrinoType()).isEqualTo("bigint");
        assertThat(columns.get(0).getNullable()).isFalse();

        // the governance set by a user
        sales.setDescription("Sales, by region");
        sales.setTags(List.of("finance"));
        sales.setUpdated(NOW.now());
        block(tables.updateTable(this.tenant, iceberg, database, sales));
        Field region = columns.get(2);
        region.setClassification("internal");
        region.setUpdated(NOW.now());
        block(fields.updateField(this.tenant, iceberg, database, sales, region));

        // nothing changed in the engine: no write
        CatalogSynchronization same = block(sync.reconcile(this.tenant, CatalogSynchronization.SCHEDULE));
        assertThat(same.tablesUnchanged()).isEqualTo(2);
        assertThat(same.tablesUpdated()).isZero();

        // the engine: "clients" dropped, "ventes" loses "region", "amount" retyped
        engine.tables.clear();
        engine.tables.add(engineTable(ns, "ventes", "m2",
                new EngineColumn(1, "id", "long", "bigint", true, 0, null),
                new EngineColumn(2, "amount", "double", "double", false, 1, null)));
        CatalogSynchronization second = block(sync.reconcile(this.tenant, CatalogSynchronization.SCHEDULE));
        assertThat(second.tablesUpdated()).isEqualTo(1);
        assertThat(second.tablesDropped()).isEqualTo(1);
        assertThat(second.fieldsDropped()).isEqualTo(1);
        Table clients = block(tables.findTableByIdOrName(this.tenant, iceberg, database, "clients"));
        assertThat(clients.getStatus()).isEqualTo("dropped");
        assertThat(clients.getDroppedAt()).isNotNull();
        Table reread = block(tables.findTableByIdOrName(this.tenant, iceberg, database, "ventes"));
        assertThat(reread.getDescription()).as("synchronization never rewrites the description").isEqualTo("Sales, by region");
        assertThat(reread.getTags()).containsExactly("finance");
        List<Field> after = block(fields.findFields(this.tenant, iceberg, database, reread));
        Field droppedRegion = after.stream().filter(f -> f.getTechnicalName().equals("region")).findFirst().orElseThrow();
        assertThat(droppedRegion.getStatus()).isEqualTo("dropped");
        assertThat(droppedRegion.getClassification()).as("the classification remains").isEqualTo("internal");
        assertThat(after.stream().filter(f -> f.getTechnicalName().equals("amount")).findFirst().orElseThrow().getType()).isEqualTo("double");

        // a dropped table leaves the search, except with include_dropped
        assertThat(block(tables.searchTables(this.tenant, query("clients", List.of(iceberg.getId())), 10))).isEmpty();
        TableSearchQuery withDropped = new TableSearchQuery("clients", null, null, null, null, null, null, null, null, true, graal.systems.security.rbac.GrantedResources.of(List.of(iceberg.getId())));
        assertThat(block(tables.searchTables(this.tenant, withDropped, 10))).extracting(TableSearchResult::getStatus).containsExactly("dropped");

        // the table comes back: active again; and an isolated event is enough (path of the REST catalog)
        engine.tables.add(engineTable(ns, "clients", "c2", new EngineColumn(1, "nom", "string", "varchar", false, 0, null)));
        block(sync.onTableChanged(this.tenant, ns, "clients"));
        assertThat(block(tables.findTableByIdOrName(this.tenant, iceberg, database, "clients")).getStatus()).isEqualTo("active");
        // an event on the namespace of ANOTHER tenant is ignored
        block(sync.onTableChanged(this.tenant, "t_other", "clients"));
        engine.tables.removeIf(t -> t.name().equals("clients"));
        block(sync.onTableChanged(this.tenant, ns, "clients"));
        assertThat(block(tables.findTableByIdOrName(this.tenant, iceberg, database, "clients")).getStatus()).isEqualTo("dropped");

        // the classification is readable by an engine policy (engine_column_policy view)
        String policy = block(client.sql("select classification from s_meta.engine_column_policy where tenant_id = :t and \"column\" = 'amount'")
                .bind("t", this.tenant.getId()).map((row, meta) -> String.valueOf(row.get("classification", String.class))).one());
        assertThat(policy).isEqualTo("null");

        CatalogSynchronization last = block(state.last(this.tenant, "iceberg"));
        assertThat(last.status()).isEqualTo(CatalogSynchronization.COMPLETED);
        assertThat(last.trigger()).isEqualTo(CatalogSynchronization.SCHEDULE);
    }

    @Test
    @DisplayName("synchronization: a TRUNCATED list marks nothing dropped")
    void truncatedListingDropsNothing() {
        FakeEngine engine = new FakeEngine();
        String ns = engine.namespace(this.tenant);
        engine.tables.add(engineTable(ns, "a", "a1"));
        engine.tables.add(engineTable(ns, "b", "b1"));
        CatalogSyncManager sync = manager(engine);
        block(sync.reconcile(this.tenant, CatalogSynchronization.SCHEDULE));
        // the engine returns one table more than the limit (lowered to 1): the list is truncated, nothing is removed
        engine.tables.clear();
        engine.tables.add(engineTable(ns, "c", "c1"));
        engine.tables.add(engineTable(ns, "d", "d1"));
        sync.maxTables = 1;
        CatalogSynchronization truncated = block(sync.reconcile(this.tenant, CatalogSynchronization.SCHEDULE));
        assertThat(truncated.truncated()).isTrue();
        assertThat(truncated.tablesDropped()).isZero();
        Layer iceberg = block(layers.findLayerByIdOrName(this.tenant, "iceberg"));
        Database database = block(databases.findDatabaseByIdOrName(this.tenant, iceberg, ns));
        assertThat(block(tables.findTableByIdOrName(this.tenant, iceberg, database, "a")).getStatus()).isEqualTo("active");
        assertThat(block(tables.findTableByIdOrName(this.tenant, iceberg, database, "b")).getStatus()).isEqualTo("active");
    }

    @Test
    @DisplayName("lease: two replicas — only one synchronizes; the request during the round is noted and replayed")
    void leaseBetweenReplicas() {
        assertThat(block(state.tryLease(this.tenant, "iceberg", "replique-1", "manual", Duration.ofMinutes(5)))).isTrue();
        assertThat(block(state.tryLease(this.tenant, "iceberg", "replique-2", "manual", Duration.ofMinutes(5))))
                .as("the other replica does not take a held lease").isFalse();
        // during the round: the synchronization requested on the other replica is QUEUED, not launched
        FakeEngine engine = new FakeEngine();
        CatalogSynchronization queued = block(manager(engine).reconcile(this.tenant, CatalogSynchronization.RUN));
        assertThat(queued.status()).isEqualTo(CatalogSynchronization.QUEUED);
        // the holder releases the lease: the request that arrived during the round tells it to replay
        assertThat(block(state.release(this.tenant, "iceberg", "replique-1",
                CatalogSynchronization.of("iceberg", CatalogSynchronization.COMPLETED, "manual")))).isTrue();
        // a false holder releases nothing
        assertThat(block(state.release(this.tenant, "iceberg", "replique-2",
                CatalogSynchronization.of("iceberg", CatalogSynchronization.COMPLETED, "manual")))).isFalse();
        assertThat(block(state.tryLease(this.tenant, "iceberg", "replique-2", "manual", Duration.ofMinutes(5)))).isTrue();
        // an EXPIRED lease (dead replica) is taken back
        block(client.sql("update s_meta.catalog_sync set lease_until = now() - interval '1 second' where tenant_id = :t")
                .bind("t", this.tenant.getId()).fetch().rowsUpdated());
        assertThat(block(state.tryLease(this.tenant, "iceberg", "replique-3", "schedule", Duration.ofMinutes(5)))).isTrue();
        // two replicas CONCURRENTLY on a free lease: exactly one wins
        Tenant fresh = new Tenant();
        fresh.setId("gov-concurrent-" + UUID.randomUUID().toString().substring(0, 6));
        List<Boolean> wins = Flux.range(0, 8)
                .flatMap(i -> state.tryLease(fresh, "iceberg", "r" + i, "manual", Duration.ofMinutes(5)), 8)
                .collectList().block(Duration.ofSeconds(30));
        assertThat(wins.stream().filter(Boolean::booleanValue).count()).isEqualTo(1);
    }

    /** The published metastores (ADR 0106, lot H2b): scripted sources and tables, a source can break down. */
    static final class FakeExternal implements graal.systems.meta.adapter.ExternalCatalogAdapter {
        final List<Source> sources = new CopyOnWriteArrayList<>();
        final Map<String, List<EngineTable>> tables = new java.util.concurrent.ConcurrentHashMap<>();
        final java.util.Set<String> failing = java.util.concurrent.ConcurrentHashMap.newKeySet();

        @Override
        public Flux<Source> sources(Tenant tenant) {
            return Flux.fromIterable(this.sources);
        }

        @Override
        public Mono<List<EngineTable>> harvest(Tenant tenant, Source source, int max) {
            if (this.failing.contains(source.id())) {
                return Mono.error(new IllegalStateException("metastore unreachable"));
            }
            List<EngineTable> all = this.tables.getOrDefault(source.id(), List.of());
            return Mono.just(all.subList(0, Math.min(all.size(), max + 1)));
        }
    }

    static EngineTable hiveTable(String db, String name, String ddl, EngineColumn... columns) {
        return new EngineTable(db, name, "hdfs://nn.lac.internal:8020/warehouse/" + db + ".db/" + name, "parquet", List.of(columns), null, null,
                "hive-ddl:" + ddl, Map.of("hive.table_type", "EXTERNAL_TABLE"));
    }

    @Test
    @DisplayName("hive layer: one database per (connection, Hive database), tables created, unchanged DDL not rewritten, vanished and unpublished dropped, outage without effect")
    void hiveLayer() {
        CatalogSyncManager sync = manager(new FakeEngine());
        FakeExternal external = new FakeExternal();
        DefaultListableBeanFactory factory = new DefaultListableBeanFactory();
        factory.registerSingleton("external", external);
        sync.setExternal(factory.getBeanProvider(graal.systems.meta.adapter.ExternalCatalogAdapter.class));

        // nothing published: no layer
        assertThat(block(sync.reconcileExternal(this.tenant, CatalogSynchronization.SCHEDULE)).status()).isEqualTo(CatalogSynchronization.COMPLETED);
        assertThat(block(layers.findLayerByIdOrName(this.tenant, "hive").hasElement())).isFalse();

        var lac = new graal.systems.meta.adapter.ExternalCatalogAdapter.Source("4f0c2a9e-1b2c-4d5e-8f90-123456789abc", "project-a", "lac");
        external.sources.add(lac);
        external.tables.put(lac.id(), new java.util.ArrayList<>(List.of(
                hiveTable("ventes", "orders", "100", new EngineColumn(1, "id", "int", "integer", false, 0, null),
                        new EngineColumn(2, "day", "string", "varchar", false, 1, "partition")),
                hiveTable("ventes", "clients", "100", new EngineColumn(1, "nom", "string", "varchar", false, 0, null)))));
        CatalogSynchronization first = block(sync.reconcileExternal(this.tenant, CatalogSynchronization.MANUAL));
        assertThat(first.layer()).isEqualTo("hive");
        assertThat(first.tablesCreated()).isEqualTo(2);
        Layer hive = block(layers.findLayerByIdOrName(this.tenant, "hive"));
        Database sales = block(databases.findDatabaseByIdOrName(this.tenant, hive, "ventes__4f0c2a9e"));
        assertThat(sales.getName()).isEqualTo("ventes (lac)");
        Table commands = block(tables.findTableByIdOrName(this.tenant, hive, sales, "orders"));
        assertThat(commands.getType()).isEqualTo("hive");
        assertThat(commands.getQualifiedName()).isEqualTo("hive.ventes.orders");
        assertThat(commands.getUri().toString()).startsWith("hdfs://nn.lac.internal:8020/");
        assertThat(block(fields.findFields(this.tenant, hive, sales, commands))).extracting(Field::getTechnicalName).containsExactly("id", "day");

        // DDL unchanged: nothing is rewritten
        assertThat(block(sync.reconcileExternal(this.tenant, CatalogSynchronization.MANUAL)).tablesUnchanged()).isEqualTo(2);

        // a broken source: nothing is marked dropped
        external.failing.add(lac.id());
        assertThat(block(sync.reconcileExternal(this.tenant, CatalogSynchronization.MANUAL)).tablesDropped()).isZero();
        external.failing.clear();

        // a table gone from the Hive database: dropped
        external.tables.get(lac.id()).removeIf(t -> t.name().equals("clients"));
        assertThat(block(sync.reconcileExternal(this.tenant, CatalogSynchronization.MANUAL)).tablesDropped()).isEqualTo(1);

        // the unpublished connection: its remaining tables become dropped, governance kept
        external.sources.clear();
        assertThat(block(sync.reconcileExternal(this.tenant, CatalogSynchronization.MANUAL)).tablesDropped()).isEqualTo(1);
        assertThat(block(tables.findTableByIdOrName(this.tenant, hive, sales, "orders")).getStatus()).isEqualTo("dropped");

        // the hive layer is reserved: a user does not create it
        assertThat(MetaManager.RESERVED_LAYERS).contains("hive");
    }
}
