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
import graal.systems.core.catalog.EngineColumn;
import graal.systems.core.catalog.EngineTable;
import graal.systems.core.catalog.TableEngine;
import graal.systems.core.extension.LakeTable;
import graal.systems.core.extension.LakeColumn;
import graal.systems.meta.CatalogSynchronization;
import graal.systems.meta.adapter.FieldRepositoryAdapter;
import graal.systems.meta.adapter.TableRepositoryAdapter;
import graal.systems.meta.adapter.TechnicalCatalogAdapter;
import graal.systems.security.rbac.RbacService;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mockito;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.r2dbc.connection.R2dbcTransactionManager;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;
import java.util.stream.IntStream;

import static graal.systems.meta.domain.CatalogGovernanceDatabaseTest.NOW;
import static graal.systems.meta.domain.CatalogGovernanceDatabaseTest.block;
import static graal.systems.meta.domain.CatalogGovernanceDatabaseTest.client;
import static graal.systems.meta.domain.CatalogGovernanceDatabaseTest.databases;
import static graal.systems.meta.domain.CatalogGovernanceDatabaseTest.fields;
import static graal.systems.meta.domain.CatalogGovernanceDatabaseTest.layers;
import static graal.systems.meta.domain.CatalogGovernanceDatabaseTest.tables;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;

/**
 * A table or a column renamed in the engine keeps its row, hence its governance, against a real
 * PostgreSQL: recognized by the Iceberg table UUID and field id.
 */
class CatalogRenameDatabaseTest {

    CatalogGovernanceDatabaseTest catalog;
    CatalogGovernanceDatabaseTest.FakeEngine engine;
    CatalogSyncManager sync;
    Tenant tenant;
    String ns;

    @BeforeAll
    static void base() throws Exception {
        CatalogGovernanceDatabaseTest.base();
    }

    @BeforeEach
    void engine() {
        this.catalog = new CatalogGovernanceDatabaseTest();
        this.catalog.tenant();
        this.tenant = this.catalog.tenant;
        this.engine = new CatalogGovernanceDatabaseTest.FakeEngine();
        this.sync = this.catalog.manager(this.engine);
        this.sync.setTransactionManager(new R2dbcTransactionManager(client.getConnectionFactory()));
        this.ns = this.engine.namespace(this.tenant);
    }

    static EngineColumn column(int id, String name, String type) {
        return new EngineColumn(id, name, type, type, false, id, null);
    }

    EngineTable table(String name, String uuid, String metadata, EngineColumn... columns) {
        return new EngineTable(this.ns, name, "s3://graal-iceberg/" + this.ns + "/" + name, "parquet", List.of(columns), 42L,
                Instant.parse("2026-10-19T10:00:00Z"), metadata, Map.of(), uuid);
    }

    CatalogSynchronization pass(EngineTable... listed) {
        this.engine.tables.clear();
        this.engine.tables.addAll(List.of(listed));
        CatalogSynchronization report = block(this.sync.reconcile(this.tenant, CatalogSynchronization.MANUAL));
        assertThat(report.status()).isEqualTo(CatalogSynchronization.COMPLETED);
        return report;
    }

    Layer layer() {
        return block(layers.findLayerByIdOrName(this.tenant, "iceberg"));
    }

    Database database() {
        return block(databases.findDatabaseByIdOrName(this.tenant, layer(), this.ns));
    }

    List<Table> rows() {
        return block(tables.findTables(this.tenant, layer(), database()));
    }

    Table row(String name) {
        return rows().stream().filter(t -> t.getTechnicalName().equals(name)).findFirst().orElseThrow();
    }

    List<Field> columns(Table table) {
        return block(fields.findFields(this.tenant, layer(), database(), table));
    }

    Field column(Table table, String name) {
        return columns(table).stream().filter(f -> f.getTechnicalName().equals(name)).findFirst().orElseThrow();
    }

    /** What a person adds: a description and a tag on the table, a classification and a tag on a column. */
    void govern(String tableName, String columnName) {
        Table table = row(tableName);
        table.setDescription("Customers of the shop");
        table.setTags(List.of("gold"));
        table.setUpdated(NOW.now());
        block(tables.updateTable(this.tenant, layer(), database(), table));
        Field field = column(table, columnName);
        field.setClassification("pii");
        field.setTags(List.of("personal"));
        field.setUpdated(NOW.now());
        block(fields.updateField(this.tenant, layer(), database(), table, field));
    }

    @Test
    @DisplayName("a renamed table is the same row: id, description, tags, columns; the old name is no longer listed")
    void renamedTable() {
        String uuid = UUID.randomUUID().toString();
        pass(table("customers", uuid, "m1", column(1, "email", "string")));
        govern("customers", "email");
        Table before = row("customers");

        CatalogSynchronization report = pass(table("clients", uuid, "m2", column(1, "email", "string")));

        assertThat(report.tablesUpdated()).isEqualTo(1);
        assertThat(report.tablesCreated()).isZero();
        assertThat(report.tablesDropped()).isZero();
        assertThat(rows()).hasSize(1);
        Table after = row("clients");
        assertThat(after.getId()).isEqualTo(before.getId());
        assertThat(after.getName()).isEqualTo("clients");
        assertThat(after.getQualifiedName()).isEqualTo("iceberg." + this.ns + ".clients");
        assertThat(after.getEngine().name()).isEqualTo("clients");
        assertThat(after.getStatus()).isEqualTo("active");
        assertThat(after.getDescription()).isEqualTo("Customers of the shop");
        assertThat(after.getTags()).containsExactly("gold");
        assertThat(column(after, "email").getClassification()).isEqualTo("pii");
        String classified = block(client.sql("select \"table\" from s_meta.engine_column_policy where tenant_id = :t and classification = 'pii'")
                .bind("t", this.tenant.getId()).map((r, m) -> r.get("table", String.class)).one());
        assertThat(classified).isEqualTo("clients");
    }

    static String uuid() {
        return UUID.randomUUID().toString();
    }

    EngineTable email(String name, String uuid) {
        return table(name, uuid, name + uuid, column(1, "email", "string"));
    }

    /** {@code customers}, governed; returns the identifier of its row. */
    String customers(String uuid) {
        pass(email("customers", uuid));
        govern("customers", "email");
        return row("customers").getId();
    }

    void assertGovernanceKept(String id) {
        Table customers = row("customers");
        assertThat(customers.getId()).isEqualTo(id);
        assertThat(customers.getStatus()).isEqualTo("active");
        assertThat(customers.getDescription()).isEqualTo("Customers of the shop");
        assertThat(customers.getTags()).containsExactly("gold");
        assertThat(column(customers, "email").getClassification()).isEqualTo("pii");
    }

    void assertBareButClassified(String name, String columnName, String governedId) {
        Table table = row(name);
        assertThat(table.getId()).isNotEqualTo(governedId);
        assertThat(table.getDescription()).isNotEqualTo("Customers of the shop");
        assertThat(table.getTags()).isNullOrEmpty();
        assertThat(column(table, columnName).getClassification()).isEqualTo("pii");
    }

    @ParameterizedTest(name = "with a pass between the two: {0}")
    @ValueSource(booleans = {false, true})
    @DisplayName("rename then recreate the old name: the governance stays with the name, the renamed one keeps the classification")
    void renamedThenRecreated(boolean passBetween) {
        String uuid = uuid();
        String id = customers(uuid);
        Table named = row("customers");
        named.setName("Our customers");
        named.setUpdated(NOW.now());
        block(tables.updateTable(this.tenant, layer(), database(), named));

        if (passBetween) {
            pass(email("customers_old", uuid));
            assertThat(row("customers_old").getId()).isEqualTo(id);
        }
        pass(email("customers", uuid()), email("customers_old", uuid));

        assertThat(rows()).hasSize(2);
        assertGovernanceKept(id);
        assertThat(row("customers").getName()).isEqualTo("Our customers");
        assertBareButClassified("customers_old", "email", id);
    }

    @ParameterizedTest(name = "tmp seen before: {0}, a pass in window {1}")
    @CsvSource({"false,1", "true,1", "false,2", "true,2", "false,12", "true,12", "false,0", "true,0"})
    @DisplayName("dbt replaces a table by renames: the final state does not depend on when the passes ran")
    void replacedByRenames(boolean tmpSeen, String windows) {
        String uuid = uuid();
        String id = customers(uuid);
        // twice: the second run meets the rows the first one left
        for (int run = 0; run < 2; run++) {
            String next = uuid();
            if (tmpSeen) {
                pass(email("customers", uuid), email("customers__dbt_tmp", next));
            }
            if (windows.contains("1")) {
                pass(email("customers__dbt_backup", uuid), email("customers__dbt_tmp", next));
                if (run == 0) {
                    // nothing holds the backup name yet: the row followed the table there, and returns below
                    assertThat(row("customers__dbt_backup").getId()).isEqualTo(id);
                }
            }
            if (windows.contains("2")) {
                pass(email("customers__dbt_backup", uuid), email("customers", next));
                assertGovernanceKept(id);
                assertThat(column(row("customers__dbt_backup"), "email").getClassification()).isEqualTo("pii");
            }
            pass(email("customers", next));
            assertGovernanceKept(id);
            uuid = next;
        }
    }

    @Test
    @DisplayName("DROP a; RENAME b TO a, both known: a keeps its row and takes the classification of b")
    void renamedOverADroppedName() {
        String b = uuid();
        pass(email("a", uuid()), email("b", b));
        govern("b", "email");
        String a = row("a").getId();

        pass(email("a", b));

        assertThat(row("a").getId()).isEqualTo(a);
        assertThat(column(row("a"), "email").getClassification()).isEqualTo("pii");
        assertThat(row("b").getStatus()).isEqualTo("dropped");
    }

    @Test
    @DisplayName("the rules of the lake see the identity of a table and of its columns, a dropped one included")
    void identitiesReachTheRules() {
        String uuid = uuid();
        pass(table("customers", uuid, "m1", column(7, "email", "string")));
        govern("customers", "email");
        TableEngine engine = row("customers").getEngine();
        LakeTable known = block(tables.findKnownTable(this.tenant, engine));
        assertThat(known).isEqualTo(new LakeTable(row("customers").getId(), engine,
                List.of(new LakeColumn("email", "string", "pii", true, 7)), uuid));

        pass(email("other", uuid()));

        assertThat(row("customers").getStatus()).isEqualTo("dropped");
        assertThat(block(tables.findKnownTable(this.tenant, engine))).isEqualTo(known);
    }

    @Test
    @Timeout(60)
    @DisplayName("a table of many columns: they are read whole before the first one is written, in one connection")
    void manyColumns() {
        EngineColumn[] wide = IntStream.rangeClosed(1, 120).mapToObj(i -> column(i, "c" + i, "string")).toArray(EngineColumn[]::new);
        String b = uuid();
        pass(table("a", uuid(), "m1", wide), table("b", b, "m2", wide));
        block(client.sql("update s_meta.field set classification = 'pii' where tenant_id = :t and table_id = :b")
                .bind("t", this.tenant.getId()).bind("b", row("b").getId()).fetch().rowsUpdated());

        pass(table("a", b, "m2", wide));

        assertThat(columns(row("a"))).hasSize(120).allMatch(f -> "pii".equals(f.getClassification()));
    }

    @Test
    @DisplayName("two tables that swap their names keep their rows, and both are classified")
    void swappedTables() {
        String one = uuid();
        String two = uuid();
        pass(email("a", one), email("b", two));
        govern("a", "email");
        String a = row("a").getId();
        String b = row("b").getId();

        pass(email("a", two), email("b", one));

        assertThat(row("a").getId()).isEqualTo(a);
        assertThat(row("b").getId()).isEqualTo(b);
        assertThat(column(row("a"), "email").getClassification()).isEqualTo("pii");
        assertThat(column(row("b"), "email").getClassification()).isEqualTo("pii");
    }

    @Test
    @DisplayName("renamed columns keep their row, classification and tags, also with a promoted type or a change of case")
    void renamedColumns() {
        String uuid = uuid();
        pass(table("t", uuid, "m1", column(1, "ssn", "int"), column(2, "Email", "string")));
        govern("t", "ssn");
        govern("t", "Email");
        String ssn = column(row("t"), "ssn").getId();
        String email = column(row("t"), "Email").getId();

        pass(table("t", uuid, "m2", column(1, "national_id", "long"), column(2, "email", "string")));

        Table table = row("t");
        assertThat(columns(table)).hasSize(2).allSatisfy(f -> assertThat(f.getStatus()).isEqualTo("active"));
        Field renamed = column(table, "national_id");
        assertThat(renamed.getId()).isEqualTo(ssn);
        assertThat(renamed.getName()).isEqualTo("national_id");
        assertThat(renamed.getType()).isEqualTo("long");
        assertThat(renamed.getClassification()).isEqualTo("pii");
        assertThat(renamed.getTags()).containsExactly("personal");
        assertThat(column(table, "email").getId()).isEqualTo(email);
        assertThat(column(table, "email").getClassification()).isEqualTo("pii");
    }

    @Test
    @DisplayName("two columns that swap their names are both classified")
    void swappedColumns() {
        String uuid = uuid();
        pass(table("t", uuid, "m1", column(1, "ssn", "string"), column(2, "note", "string")));
        govern("t", "ssn");

        pass(table("t", uuid, "m2", column(1, "note", "string"), column(2, "ssn", "string")));

        assertThat(column(row("t"), "note").getClassification()).isEqualTo("pii");
        assertThat(column(row("t"), "ssn").getClassification()).isEqualTo("pii");
    }

    @ParameterizedTest(name = "with a pass between the two: {0}")
    @ValueSource(booleans = {false, true})
    @DisplayName("column renamed then the old name added again: both classified, the old name keeps its row")
    void columnRenamedThenAddedAgain(boolean passBetween) {
        String uuid = uuid();
        pass(table("t", uuid, "m1", column(1, "ssn", "string")));
        govern("t", "ssn");
        String id = column(row("t"), "ssn").getId();

        if (passBetween) {
            pass(table("t", uuid, "m2", column(1, "national_id", "string")));
        }
        pass(table("t", uuid, "m3", column(1, "national_id", "string"), column(2, "ssn", "string")));

        Table table = row("t");
        assertThat(column(table, "ssn").getId()).isEqualTo(id);
        assertThat(column(table, "ssn").getTags()).containsExactly("personal");
        assertThat(column(table, "ssn").getClassification()).isEqualTo("pii");
        assertThat(column(table, "national_id").getClassification()).isEqualTo("pii");
        assertThat(column(table, "national_id").getTags()).isNullOrEmpty();
    }

    @Test
    @DisplayName("a name taken again after more than 24 hours is a new, bare table")
    void nameTakenAgainLater() {
        String uuid = uuid();
        String id = customers(uuid);
        pass(email("customers_old", uuid));
        block(client.sql("update s_meta.\"table\" set engine_renamed_at = now() - interval '25 hours' where tenant_id = :t")
                .bind("t", this.tenant.getId()).fetch().rowsUpdated());

        pass(email("customers", uuid()), email("customers_old", uuid));

        assertThat(row("customers_old").getId()).isEqualTo(id);
        assertThat(row("customers").getId()).isNotEqualTo(id);
        assertThat(column(row("customers"), "email").getClassification()).isNull();
    }

    @Test
    @DisplayName("an event on a name another table now holds asks for a full pass, without the lease nor waiting for it")
    void eventOnAReplacedName() throws Exception {
        String uuid = uuid();
        String id = customers(uuid);
        EngineTable replacement = email("customers", uuid());
        this.engine.tables.clear();
        this.engine.tables.addAll(List.of(replacement, email("customers_old", uuid)));

        // a pass is running elsewhere, on what it had listed before
        assertThat(block(CatalogGovernanceDatabaseTest.state.tryLease(this.tenant, "iceberg", "another", "manual", Duration.ofMinutes(15)))).isTrue();
        assertThat(block(this.sync.onTableChanged(this.tenant, this.ns, "customers"))).isEqualTo(replacement);
        assertThat(rows()).as("nothing is decided on one table").extracting(Table::getTechnicalName).containsExactly("customers");
        assertGovernanceKept(id);
        block(CatalogGovernanceDatabaseTest.state.release(this.tenant, "iceberg", "another",
                CatalogSynchronization.of("iceberg", CatalogSynchronization.COMPLETED, "manual")));

        this.engine.listed = new CompletableFuture<>();
        assertThat(block(this.sync.onTableChanged(this.tenant, this.ns, "customers"))).as("before the list is there").isEqualTo(replacement);
        this.engine.listed.complete(null);
        until("the pass it asked for", () -> rows().size() == 2 && replacement.uuid().equals(row("customers").getEngineUuid()));
        assertGovernanceKept(id);
        assertBareButClassified("customers_old", "email", id);
    }

    /** For what nobody waits for. */
    static void until(String what, BooleanSupplier done) throws InterruptedException {
        for (int i = 0; i < 200; i++) {
            if (done.getAsBoolean()) {
                return;
            }
            Thread.sleep(50);
        }
        fail("still waiting after 10 s for " + what);
    }

    @Test
    @Timeout(60)
    @DisplayName("a table nobody has seen yet, asked for by many at once: each is answered, and there is one row")
    void manyFirstQuestionsAtOnce() {
        EngineTable table = table("t", uuid(), "m1", column(1, "a", "string"), column(2, "b", "string"));
        this.engine.tables.add(table);

        List<EngineTable> answers = block(Flux.range(0, 24)
                .flatMap(i -> this.sync.onTableChanged(this.tenant, this.ns, "t").subscribeOn(Schedulers.parallel()), 24));

        assertThat(answers).hasSize(24).containsOnly(table);
        assertThat(rows()).extracting(Table::getTechnicalName).containsExactly("t");
        assertThat(columns(row("t"))).extracting(Field::getTechnicalName).containsExactlyInAnyOrder("a", "b");
    }

    @Test
    @DisplayName("a reader carries a table over while a pass is about to: the pass starts again, and completes")
    void aPassOvertakenByAReader() {
        this.engine.tables.addAll(List.of(email("a", uuid()), email("t", uuid()), email("z", uuid())));
        CatalogSyncManager reader = this.sync;
        TableRepositoryAdapter spy = Mockito.spy(tables);
        // Its own subscription: not the transaction of the pass, as from another request.
        Mockito.doAnswer(i -> Mono.fromFuture(reader.onTableChanged(this.tenant, this.ns, "t").toFuture())
                        .then(tables.createTable(this.tenant, i.getArgument(1), i.getArgument(2), i.getArgument(3))))
                .when(spy).createTable(any(), any(), any(), argThat(t -> t != null && "t".equals(t.getTechnicalName())));
        this.sync = failingOnce(spy, fields);

        CatalogSynchronization report = block(this.sync.reconcile(this.tenant, CatalogSynchronization.MANUAL));

        assertThat(report.status()).isEqualTo(CatalogSynchronization.COMPLETED);
        assertThat(rows()).extracting(Table::getTechnicalName).containsExactlyInAnyOrder("a", "t", "z");
        assertThat(columns(row("t"))).extracting(Field::getTechnicalName).containsExactly("email");
    }

    @Test
    @DisplayName("a pass whose caller leaves gives its turn back: the next one does not wait for the end of the lease")
    void aPassGivenUp() throws Exception {
        this.engine.tables.add(email("t", uuid()));
        this.engine.listed = new CompletableFuture<>();
        Disposable page = this.sync.reconcile(this.tenant, CatalogSynchronization.MANUAL).subscribe();
        until("the pass to start", () -> CatalogSynchronization.RUNNING.equals(lastPass()));

        page.dispose();

        until("the lease", () -> CatalogSynchronization.FAILED.equals(lastPass()));
        this.engine.listed = CompletableFuture.completedFuture(null);
        assertThat(block(this.sync.reconcile(this.tenant, CatalogSynchronization.MANUAL)).status()).isEqualTo(CatalogSynchronization.COMPLETED);
    }

    String lastPass() {
        return CatalogGovernanceDatabaseTest.state.last(this.tenant, "iceberg").map(CatalogSynchronization::status)
                .blockOptional(Duration.ofSeconds(30)).orElse(null);
    }

    @Test
    @DisplayName("dropped and recreated under the same name, or another table under it: matched by name, no field id followed")
    void recreated() {
        String uuid = UUID.randomUUID().toString();
        pass(table("t", uuid, "m1", column(1, "ssn", "string")));
        govern("t", "ssn");
        String id = row("t").getId();
        pass();
        assertThat(row("t").getStatus()).isEqualTo("dropped");

        // same field id, another table: "other" is not "ssn" renamed
        pass(table("t", UUID.randomUUID().toString(), "n1", column(1, "other", "string")));

        assertThat(row("t").getId()).isEqualTo(id);
        assertThat(row("t").getStatus()).isEqualTo("active");
        assertThat(row("t").getDescription()).isEqualTo("Customers of the shop");
        assertThat(column(row("t"), "ssn").getStatus()).isEqualTo("dropped");
        assertThat(column(row("t"), "other").getClassification()).isNull();
    }

    @Test
    @DisplayName("a table registered under two names carries one UUID: two rows, and nothing is guessed")
    void twoNamesOneUuid() {
        String uuid = UUID.randomUUID().toString();
        pass(table("a", uuid, "m1"));
        govern0("a");
        String id = row("a").getId();

        assertThat(pass(table("a", uuid, "m1"), table("b", uuid, "m1")).tablesCreated()).isEqualTo(1);
        assertThat(row("a").getId()).isEqualTo(id);
        assertThat(row("b").getDescription()).isNotEqualTo("Customers of the shop");

        // "a" renamed while "b" stays registered: the UUID is listed twice, so by name
        pass(table("b", uuid, "m1"), table("c", uuid, "m1"));
        assertThat(row("a").getStatus()).isEqualTo("dropped");
        assertThat(row("c").getId()).isNotEqualTo(id);
    }

    void govern0(String name) {
        Table table = row(name);
        table.setDescription("Customers of the shop");
        table.setUpdated(NOW.now());
        block(tables.updateTable(this.tenant, layer(), database(), table));
    }

    @Test
    @DisplayName("first pass after the upgrade: identities are received by name, no rename is guessed, the next one is followed")
    void firstPassAfterUpgrade() {
        String uuid = UUID.randomUUID().toString();
        pass(table("t", null, "m1", column(1, "ssn", "string")), table("u", null, "u1"));
        govern("t", "ssn");
        String id = row("t").getId();
        block(client.sql("update s_meta.field set engine_field_id = null where tenant_id = :t").bind("t", this.tenant.getId())
                .fetch().rowsUpdated());

        // "u" renamed during the upgrade: it had no UUID
        CatalogSynchronization upgraded = pass(table("t", uuid, "m1", column(1, "ssn", "string")),
                table("v", UUID.randomUUID().toString(), "u1"));
        assertThat(upgraded.tablesUpdated()).as("the metadata file did not change, the row still receives its identity").isEqualTo(1);
        assertThat(upgraded.tablesCreated()).isEqualTo(1);
        assertThat(upgraded.tablesDropped()).isEqualTo(1);
        assertThat(pass(table("t", uuid, "m1", column(1, "ssn", "string"))).tablesUnchanged()).isEqualTo(1);

        pass(table("w", uuid, "m2", column(1, "national_id", "string")));
        assertThat(row("w").getId()).isEqualTo(id);
        assertThat(column(row("w"), "national_id").getClassification()).isEqualTo("pii");
    }

    @Test
    @DisplayName("truncated list: the engine is asked for the old name; an event follows a rename too")
    void truncatedListAndEvents() {
        String uuid = UUID.randomUUID().toString();
        pass(table("t", uuid, "m1"), table("z", UUID.randomUUID().toString(), "z1"));
        String id = row("t").getId();
        this.sync.maxTables = 1;
        CatalogSynchronization truncated = pass(table("s", uuid, "m2"), table("z", UUID.randomUUID().toString(), "z1"));
        assertThat(truncated.truncated()).isTrue();
        assertThat(row("s").getId()).isEqualTo(id);

        this.engine.tables.clear();
        this.engine.tables.add(table("r", uuid, "m3"));
        block(this.sync.onTableChanged(this.tenant, this.ns, "r"));
        assertThat(row("r").getId()).isEqualTo(id);
        assertThat(rows()).extracting(Table::getTechnicalName).containsExactlyInAnyOrder("r", "z");

        // "s" created again: the row takes its name back, and "r", still there, is a new one
        this.engine.tables.add(table("s", UUID.randomUUID().toString(), "s1"));
        block(this.sync.onTableChanged(this.tenant, this.ns, "s"));
        assertThat(row("s").getId()).isEqualTo(id);
        assertThat(row("r").getId()).isNotEqualTo(id);
    }

    /** A manager whose writes of one kind fail once, on the real database and in its transactions. */
    CatalogSyncManager failingOnce(TableRepositoryAdapter tableWrites, FieldRepositoryAdapter fieldWrites) {
        DefaultListableBeanFactory factory = new DefaultListableBeanFactory();
        factory.registerSingleton("engine", this.engine);
        CatalogSyncManager manager = new CatalogSyncManager(factory.getBeanProvider(TechnicalCatalogAdapter.class), layers, databases,
                tableWrites, fieldWrites, CatalogGovernanceDatabaseTest.state, Mockito.mock(RbacService.class), NOW);
        manager.setTransactionManager(new R2dbcTransactionManager(client.getConnectionFactory()));
        return manager;
    }

    @Test
    @DisplayName("a classification that cannot be written rolls the tables back; the next pass gives it")
    void classificationFailure() {
        String uuid = uuid();
        String id = customers(uuid);
        Table before = row("customers");
        FieldRepositoryAdapter spy = Mockito.spy(fields);
        Mockito.doReturn(Mono.error(new IllegalStateException("cannot write"))).doCallRealMethod()
                .when(spy).raiseClassification(any(), any(), any(), any(), any(), any());
        this.sync = failingOnce(tables, spy);
        EngineTable replacement = email("customers", uuid());
        this.engine.tables.clear();
        this.engine.tables.addAll(List.of(replacement, email("customers_old", uuid)));

        assertThat(block(this.sync.reconcile(this.tenant, CatalogSynchronization.MANUAL)).status()).isEqualTo(CatalogSynchronization.FAILED);

        assertThat(rows()).hasSize(1);
        Table after = row("customers");
        assertThat(after.getId()).isEqualTo(id);
        assertThat(after.getEngineUuid()).isEqualTo(before.getEngineUuid());
        assertThat(after.getEngineMetadataLocation()).isEqualTo(before.getEngineMetadataLocation());

        pass(replacement, email("customers_old", uuid));
        assertGovernanceKept(id);
        assertBareButClassified("customers_old", "email", id);
    }

    @Test
    @DisplayName("a column that cannot be written leaves the renamed table under its former name, metadata included")
    void columnFailureRollsTheRenameBack() {
        String uuid = uuid();
        String id = customers(uuid);
        Table before = row("customers");
        FieldRepositoryAdapter spy = Mockito.spy(fields);
        Mockito.doReturn(Mono.error(new IllegalStateException("cannot write"))).doCallRealMethod()
                .when(spy).createField(any(), any(), any(), any(), any());
        this.sync = failingOnce(tables, spy);
        EngineTable renamed = table("clients", uuid, "m2", column(1, "email", "string"), column(2, "added", "string"));
        this.engine.tables.clear();
        this.engine.tables.add(renamed);

        assertThat(block(this.sync.reconcile(this.tenant, CatalogSynchronization.MANUAL)).status()).isEqualTo(CatalogSynchronization.FAILED);

        assertThat(rows()).extracting(Table::getTechnicalName).containsExactly("customers");
        assertThat(row("customers").getEngineMetadataLocation()).isEqualTo(before.getEngineMetadataLocation());

        pass(renamed);
        assertThat(row("clients").getId()).isEqualTo(id);
        assertThat(columns(row("clients"))).hasSize(2);
    }

    @Test
    @DisplayName("an unreadable table keeps its row and its columns as they were last read")
    void unreadableTable() {
        String uuid = uuid();
        String id = customers(uuid);
        Table before = row("customers");

        CatalogSynchronization report = pass(new EngineTable(this.ns, "customers", null, null, null, null, null, null, Map.of()));

        assertThat(report.tablesUnchanged()).isEqualTo(1);
        assertThat(report.fieldsDropped()).isZero();
        assertGovernanceKept(id);
        Table after = row("customers");
        assertThat(column(after, "email").getStatus()).isEqualTo("active");
        assertThat(after.getFormat()).isEqualTo(before.getFormat());
        assertThat(after.getUri()).isEqualTo(before.getUri());
        assertThat(after.getEngineMetadataLocation()).isEqualTo(before.getEngineMetadataLocation());
    }
}
