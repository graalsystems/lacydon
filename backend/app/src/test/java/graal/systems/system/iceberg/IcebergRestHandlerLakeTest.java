package graal.systems.system.iceberg;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.RbacService;
import graal.systems.system.port.TenantManagerInputPort;
import org.apache.iceberg.BaseTable;
import org.apache.iceberg.PartitionSpec;
import org.apache.iceberg.Schema;
import org.apache.iceberg.TableMetadata;
import org.apache.iceberg.TableOperations;
import org.apache.iceberg.catalog.Namespace;
import org.apache.iceberg.catalog.TableIdentifier;
import org.apache.iceberg.exceptions.NoSuchTableException;
import org.apache.iceberg.io.FileIO;
import org.apache.iceberg.jdbc.JdbcCatalog;
import org.apache.iceberg.types.Types;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.http.MediaType;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Mono;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;

/** ADR 0136, graal-api's own catalog (jdbc mode): what a run is served and signed while a module governs the reads. */
class IcebergRestHandlerLakeTest {

    private static final String TENANT = "energie-demo";
    private static final String IDENTITY = "8ec9ad4f-2010-4815-bdeb-4a4358850ba9";
    private static final String NS = "t_energie_demo";
    private static final String S3 = "http://s3.local:8333";
    private static final String ROOT = "s3://graal-iceberg/" + NS + "/";
    private static final String KEYS = S3 + "/graal-iceberg/" + NS + "/";
    private static final String V1 = "/iceberg/" + TENANT + "/v1";
    private static final String TABLES = V1 + "/namespaces/" + NS + "/tables";
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final FakeLakeAccess lake = new FakeLakeAccess();
    /** May the run write the lake? */
    private volatile boolean writer;
    /** name → [location, write.data.path or null]: what this catalog holds. */
    private final Map<String, String[]> tables = new ConcurrentHashMap<>();
    private final JdbcCatalog catalog = Mockito.mock(JdbcCatalog.class);
    private IcebergCatalogs catalogs;
    private IcebergRestHandler handler;
    private WebTestClient client;

    @BeforeEach
    void start() {
        // As a module that hides what the platform's catalog does not know.
        this.lake.refusesUnknown = true;
        this.lake.restricted.add("salaries");
        table("meters", ROOT + "meters", null);
        table("salaries", ROOT + "salaries", ROOT + "archive/salaries");
        this.catalogs = Mockito.spy(new IcebergCatalogs(new IcebergSettings("jdbc:postgresql://db/iceberg", "u", "p", "graal",
                "s3://graal-iceberg/", S3, S3, "us-east-1", "AKIDEXAMPLE", "xxxxxxxx", "http://graal-api-svc")));
        Mockito.doReturn(this.catalog).when(this.catalogs).catalog();
        Mockito.doReturn(Mockito.mock(FileIO.class)).when(this.catalogs).io();
        Mockito.when(this.catalog.namespaceExists(any(Namespace.class))).thenReturn(true);
        Mockito.when(this.catalog.loadTable(any(TableIdentifier.class))).thenAnswer(i -> {
            String name = i.<TableIdentifier>getArgument(0).name();
            if (!this.tables.containsKey(name)) {
                throw new NoSuchTableException("no table %s", name);
            }
            TableOperations ops = Mockito.mock(TableOperations.class);
            TableMetadata metadata = metadata(name);
            Mockito.when(ops.current()).thenReturn(metadata);
            Mockito.when(ops.refresh()).thenReturn(metadata);
            return new BaseTable(ops, name);
        });

        TenantManagerInputPort tenants = Mockito.mock(TenantManagerInputPort.class);
        Tenant tenant = new Tenant();
        tenant.setId(TENANT);
        Mockito.when(tenants.findTenantById(anyString())).thenReturn(Mono.just(tenant));
        RbacService rbac = Mockito.mock(RbacService.class);
        Mockito.when(rbac.doIfPermission(any(Tenant.class), anyString(), anyString(), anyString(), org.mockito.ArgumentMatchers.<Mono<Object>>any()))
                .thenAnswer(i -> i.getArgument(4));
        Mockito.when(rbac.hasPermission(any(Tenant.class), eq(CommonActions.TENANT), eq(TENANT), eq(CommonActions.CATALOG_EDIT)))
                .thenAnswer(i -> Mono.fromSupplier(() -> this.writer));
        this.handler = new IcebergRestHandler(this.catalogs, rbac, tenants).withIsolation(null, false).withLakeFiles(this.lake.files());
        var run = RunTokenAuthenticator.authenticationOf(new RunTokens.Claims(TENANT, "job-1", "run-1", IDENTITY, Instant.now()),
                "grt1.x.y", Instant.now());
        this.client = WebTestClient.bindToRouterFunction(new IcebergRestConfig().icebergRestRouterFunction(this.handler))
                .webFilter((exchange, chain) -> chain.filter(exchange).contextWrite(ReactiveSecurityContextHolder.withAuthentication(run)))
                .build();
    }

    private TableMetadata metadata(String name) {
        String[] t = this.tables.get(name);
        return TableMetadata.newTableMetadata(new Schema(Types.NestedField.optional(1, "k", Types.LongType.get())),
                PartitionSpec.unpartitioned(), t[0], t[1] == null ? Map.of() : Map.of("write.data.path", t[1]));
    }

    /** A table of this catalog, that the platform's catalog knows. */
    private void table(String name, String location, String dataPath) {
        this.tables.put(name, new String[]{location, dataPath});
        this.lake.knows(name, dataPath == null ? new String[]{location} : new String[]{location, dataPath});
    }

    /** Dropped, its files still there: only the platform's catalog remembers it. */
    private void dropped(String name) {
        this.tables.remove(name);
    }

    private int delete(String path) {
        return this.client.delete().uri(path).exchange().returnResult(String.class).getStatus().value();
    }

    private int sign(String method, String uri) {
        return this.client.post().uri(V1 + "/aws/s3/sign").contentType(MediaType.APPLICATION_JSON)
                .bodyValue(JSON.writeValueAsString(Map.of("method", method, "uri", uri, "headers", Map.of())))
                .exchange().returnResult(String.class).getStatus().value();
    }

    private int get(String path) {
        return this.client.get().uri(path).exchange().returnResult(String.class).getStatus().value();
    }

    private int post(String path, String body) {
        return this.client.post().uri(path).contentType(MediaType.APPLICATION_JSON).bodyValue(body)
                .exchange().returnResult(String.class).getStatus().value();
    }

    private static String list(String prefix) {
        return S3 + "/graal-iceberg?list-type=2&prefix=" + prefix.replace("/", "%2F");
    }

    @Test
    @DisplayName("load: the restricted table is refused before it is read, the open one served and recorded once with the run")
    void load() {
        String refusal = new String(this.client.get().uri(TABLES + "/salaries").exchange().expectStatus().isForbidden()
                .expectBody().returnResult().getResponseBody(), StandardCharsets.UTF_8);
        assertThat(refusal).contains("ForbiddenException", "salaries", "SQL", "cleared");
        Mockito.verify(this.catalog, Mockito.never()).loadTable(any(TableIdentifier.class));
        assertThat(this.lake.recorded).isEmpty();

        assertThat(get(TABLES + "/meters")).isEqualTo(200);
        assertThat(this.lake.recordedTables()).containsExactly("meters");
        assertThat(this.lake.recorded.get(0).runId()).isEqualTo("run-1");
        assertThat(this.lake.asked).contains("CLIENT " + IDENTITY + " iceberg." + NS + ".meters");
    }

    @Test
    @DisplayName("sign: a run that holds an open table is refused every file of a restricted one, however it is written")
    void readsOfARestrictedTableAreNotSigned() {
        assertThat(get(TABLES + "/meters")).isEqualTo(200);
        for (String uri : new String[]{
                KEYS + "salaries/data/x.parquet",
                KEYS + "salaries/metadata/v1.metadata.json",
                KEYS + "archive/salaries/x.parquet",                            // its write.data.path
                "http://graal-iceberg.s3.local:8333/" + NS + "/salaries/data/x.parquet",
                KEYS + "%73alaries/data/x.parquet",
                KEYS + "meters/../salaries/data/x.parquet",
                KEYS + "meters/%2E%2E/salaries/data/x.parquet",
                KEYS + "meters%2F..%2Fsalaries%2Fdata%2Fx.parquet",
                KEYS + "meters/./x.parquet",
                KEYS + "meters//x.parquet",
                KEYS + "meters/a+b.parquet",
                KEYS + "meters/x.parquet;salaries",
                KEYS + "salaries",
                "http://graal-iceberg.s3.local:8333/" + NS + "%2Fsalaries%2Fdata%2Fx.parquet"}) {
            assertThat(sign("GET", uri)).as("GET " + uri).isEqualTo(403);
            assertThat(sign("HEAD", uri)).as("HEAD " + uri).isEqualTo(403);
        }
        assertThat(sign("GET", KEYS + "salaries/data/x.parquet?versionId=1")).isEqualTo(403);
        assertThat(sign("GET", KEYS + "salaries/data/x.parquet?uploadId=1")).isEqualTo(403);
        assertThat(this.lake.recordedTables()).containsExactly("meters");
    }

    @Test
    @DisplayName("sign: a file of no table is for who may write the lake, who could create that table; HEAD is judged as GET")
    void aFileOfNoTable() {
        String directoryOfTheEngine = "orders-0123456789abcdef0123456789abcdef";
        for (boolean writes : new boolean[]{false, true}) {
            this.writer = writes;
            for (String method : new String[]{"GET", "HEAD"}) {
                for (String uri : new String[]{KEYS + "fresh/data/x.parquet", KEYS + "meters-old/x.parquet"}) {
                    assertThat(sign(method, uri)).as(method + " " + uri + (writes ? " by a writer" : " by a reader")).isEqualTo(writes ? 200 : 403);
                }
                for (String uri : new String[]{KEYS + "meters.parquet", KEYS + directoryOfTheEngine + "/data/x.parquet"}) {
                    assertThat(sign(method, uri)).as("no table can be created there: " + method + " " + uri).isEqualTo(403);
                }
            }
        }
        assertThat(this.lake.asked).as("nothing to ask the module").isEmpty();
        assertThat(this.lake.recorded).isEmpty();
    }

    @Test
    @DisplayName("sign: under a name of no table, the files of a hidden one stay closed to who was just signed the others")
    void aHiddenTableUnderAnUnbornName() {
        this.writer = true;
        assertThat(sign("GET", KEYS + "archive/x.parquet")).isEqualTo(200);
        assertThat(sign("GET", KEYS + "archive/salaries/x.parquet")).isEqualTo(403);
        assertThat(sign("HEAD", KEYS + "archive/salaries/x.parquet")).isEqualTo(403);
        assertThat(sign("GET", KEYS + "archive/y.parquet")).isEqualTo(200);
        assertThat(sign("GET", list(NS + "/archive/"))).isEqualTo(403);
    }

    @Test
    @DisplayName("what a dropped hidden table left is neither listed, nor read, nor taken over by a table created in its place")
    void leftoversOfADroppedTable() {
        String directory = "orders-0123456789abcdef0123456789abcdef";
        table("orders", ROOT + directory, null);
        table("ledger", ROOT + "old/ledger", null);
        this.lake.restricted.addAll(List.of("orders", "ledger"));
        dropped("orders");
        dropped("ledger");
        this.writer = true;
        String create = "{\"name\":\"%s\",\"stage-create\":%s,\"schema\":{\"type\":\"struct\",\"fields\":[]}}";
        String commit = "{\"requirements\":[{\"type\":\"assert-create\"}],\"updates\":[]}";
        for (String file : new String[]{directory + "/data/x.parquet", "old/ledger/data/x.parquet"}) {
            assertThat(sign("GET", KEYS + file)).as(file).isEqualTo(403);
            assertThat(sign("HEAD", KEYS + file)).as(file).isEqualTo(403);
        }
        for (String prefix : new String[]{directory + "/", directory + "/data/", "old/", "old/ledger/"}) {
            assertThat(sign("GET", list(NS + "/" + prefix))).as(prefix).isEqualTo(403);
        }
        for (String name : new String[]{directory, "old", "ledger", "orders"}) {
            assertThat(post(TABLES, create.formatted(name, false))).as(name).isEqualTo(403);
            assertThat(post(TABLES, create.formatted(name, true))).as(name + ", staged").isEqualTo(403);
            assertThat(post(TABLES + "/" + name, commit)).as("commit of " + name).isEqualTo(403);
        }
        assertThat(this.lake.recorded).isEmpty();

        // Nothing hidden in what they left: it was the rule, not the path.
        this.lake.restricted.removeAll(List.of("orders", "ledger"));
        this.writer = false;
        assertThat(sign("GET", KEYS + "old/ledger/data/x.parquet")).isEqualTo(200);
        assertThat(sign("GET", list(NS + "/old/ledger/"))).isEqualTo(200);
        assertThat(post(TABLES, create.formatted("old", true))).isNotIn(403, 503);
        assertThat(post(TABLES, create.formatted(directory, true))).as("a name the catalog could forget").isEqualTo(403);
    }

    @Test
    @DisplayName("a table the catalog remembers without knowing where it was: what lies under its name is its own")
    void leftoversOfATableOfNoKnownPlace() {
        this.lake.remembered.addAll(Set.of("bygone", "buried"));
        this.lake.restricted.add("buried");
        assertThat(sign("GET", KEYS + "bygone/data/x.parquet")).isEqualTo(200);
        assertThat(this.lake.recordedTables()).containsExactly("bygone");
        assertThat(sign("GET", list(NS + "/bygone/data/"))).isEqualTo(200);
        this.writer = true;
        assertThat(sign("GET", KEYS + "buried/data/x.parquet")).isEqualTo(403);
        assertThat(sign("GET", list(NS + "/buried/data/"))).isEqualTo(403);
    }

    @Test
    @DisplayName("DROP TABLE … PURGE as Spark does it: the table is dropped, then its files are read, listed and deleted")
    void purge() {
        assertThat(get(TABLES + "/meters")).isEqualTo(200);
        assertThat(delete(TABLES + "/meters")).isNotIn(403, 503);
        dropped("meters");
        assertThat(sign("GET", KEYS + "meters/metadata/v1.metadata.json")).isEqualTo(200);
        assertThat(sign("GET", KEYS + "meters/metadata/snap-1.avro")).isEqualTo(200);
        assertThat(sign("GET", list(NS + "/meters/"))).isEqualTo(200);
        assertThat(sign("DELETE", KEYS + "meters/data/x.parquet")).isEqualTo(200);
    }

    @Test
    @DisplayName("sign: a table declared inside, or around, a restricted one opens nothing of it")
    void overlappingTablesOpenNothing() {
        table("inside", ROOT + "salaries/data", null);
        table("around", "s3://graal-iceberg/" + NS, null);
        table("vault", ROOT + "meters/vault", null);
        this.lake.restricted.add("vault");
        // A restricted table inside open ones: every one is asked about before any opening is recorded.
        assertThat(sign("GET", KEYS + "meters/vault/x.parquet")).isEqualTo(403);
        assertThat(this.lake.recorded).isEmpty();
        assertThat(sign("GET", KEYS + "salaries/data/x.parquet")).isEqualTo(403);
        assertThat(sign("GET", KEYS + "meters/data/x.parquet")).isEqualTo(200);
        assertThat(sign("GET", list(NS + "/salaries/data/"))).isEqualTo(403);
        // Listed after the open one it is in.
        assertThat(sign("GET", list(NS + "/meters/"))).isEqualTo(403);
        assertThat(sign("GET", list(NS + "/meters/data/"))).isEqualTo(200);
        // Inside the one that is around them all, but the start of several names: nobody has asked which.
        assertThat(sign("GET", list(NS + "/meter"))).isEqualTo(403);
        // Loaded, a table hands over its whole directory.
        String refusal = new String(this.client.get().uri(TABLES + "/meters").exchange().expectStatus().isForbidden()
                .expectBody().returnResult().getResponseBody(), StandardCharsets.UTF_8);
        assertThat(refusal).contains("vault keeps, or kept until it was dropped, files in the directory of meters");
    }

    @Test
    @DisplayName("sign: an append to an open table still reads and writes what it needs, and is recorded once")
    void anAppendStillWorks() {
        assertThat(get(TABLES + "/meters")).isEqualTo(200);
        assertThat(sign("GET", KEYS + "meters/metadata/snap-1.avro")).isEqualTo(200);
        assertThat(sign("GET", KEYS + "meters/metadata/m1.avro")).isEqualTo(200);
        assertThat(sign("HEAD", KEYS + "meters/data/new.parquet")).isEqualTo(200);
        assertThat(sign("PUT", KEYS + "meters/data/new.parquet")).isEqualTo(200);
        assertThat(sign("POST", KEYS + "meters/data/new.parquet?uploads")).isEqualTo(200);
        assertThat(sign("DELETE", KEYS + "meters/data/new.parquet")).isEqualTo(200);
        assertThat(sign("GET", KEYS + "meters/data/day=1%253A00/x.parquet")).isEqualTo(200);
        assertThat(this.lake.recordedTables()).containsExactly("meters");
    }

    @Test
    @DisplayName("sign: a file read of an open table is recorded even when the table was never loaded")
    void aReadWithoutALoadIsRecorded() {
        assertThat(sign("GET", KEYS + "meters/data/x.parquet")).isEqualTo(200);
        assertThat(sign("GET", KEYS + "meters/data/y.parquet")).isEqualTo(200);
        assertThat(this.lake.recordedTables()).containsExactly("meters");
    }

    @Test
    @DisplayName("sign: a listing shows names only of open tables; partition values are in the names")
    void listings() {
        this.writer = true;
        assertThat(sign("GET", list(NS + "/meters/"))).isEqualTo(200);
        assertThat(sign("GET", list(NS + "/meters/data/region="))).isEqualTo(200);
        for (String prefix : new String[]{NS + "/", NS + "/salaries/", NS + "/salaries/data/", NS + "/sal", NS + "/archive/",
                NS + "/archive/salaries/", NS + "/new_table/",
                // Without the slash, those of meters-old and meters2 too.
                NS + "/meters",
                // What a server could read otherwise than we do.
                NS + "/meters/../salaries/", NS + "/meters/%2E%2E/salaries/", NS + "/meters//", NS + "/meters/+", NS + "/meters/;prefix=x"}) {
            assertThat(sign("GET", list(prefix))).as(prefix).isEqualTo(403);
        }
        assertThat(sign("GET", list(NS + "/meters/") + "&prefix=" + NS + "%2Fsalaries%2F")).isEqualTo(400);
        assertThat(sign("GET", list(NS + "/meters/") + "&start-after=a+b")).isEqualTo(403);
        assertThat(this.lake.recorded).as("names, not contents").isEmpty();
    }

    @Test
    @DisplayName("sign: a table another run created a moment ago is read at once, by who may only read")
    void aNewTableIsFound() {
        assertThat(sign("GET", KEYS + "fresh/metadata/snap.avro")).isEqualTo(403);
        table("fresh", ROOT + "fresh", null);
        assertThat(sign("GET", KEYS + "fresh/metadata/snap.avro")).isEqualTo(200);
        assertThat(this.lake.recordedTables()).containsExactly("fresh");
        // And found hidden just as soon.
        assertThat(sign("GET", KEYS + "secret/metadata/snap.avro")).isEqualTo(403);
        this.lake.restricted.add("secret");
        table("secret", ROOT + "secret", null);
        this.writer = true;
        assertThat(sign("GET", KEYS + "secret/metadata/snap.avro")).isEqualTo(403);
    }

    @Test
    @DisplayName("sign: the tasks of a run open their files all at once, which is one question and one opening")
    void manyFirstReadsAtOnce() throws Exception {
        this.lake.delay = Duration.ofMillis(200);
        List<Callable<Integer>> reads = IntStream.range(0, 60).<Callable<Integer>>mapToObj(i -> () -> sign("GET", KEYS + "meters/data/" + i + ".parquet")).toList();
        try (ExecutorService tasks = Executors.newVirtualThreadPerTaskExecutor()) {
            for (Future<Integer> read : tasks.invokeAll(reads)) {
                assertThat(read.get()).isEqualTo(200);
            }
        }
        assertThat(this.lake.readAgain).containsExactly("meters");
        assertThat(this.lake.asked).hasSize(1);
        assertThat(this.lake.recordedTables()).containsExactly("meters");
    }

    @Test
    @DisplayName("create, commit, drop: nothing over another table's directory, nothing on a restricted table")
    void writes() {
        String schema = "\"schema\":{\"type\":\"struct\",\"fields\":[]}";
        for (String body : new String[]{
                "{\"name\":\"copy\",\"location\":\"" + ROOT + "salaries\"," + schema + "}",
                "{\"name\":\"copy\",\"location\":\"" + ROOT + "copy/../salaries\"," + schema + "}",
                "{\"name\":\"copy\",\"properties\":{\"write.data.path\":\"" + ROOT + "salaries\"}," + schema + "}",
                "{\"name\":\"salaries\",\"stage-create\":true," + schema + "}",
                "{\"name\":\"salaries/data\"," + schema + "}"}) {
            assertThat(post(TABLES, body)).as(body).isEqualTo(403);
        }
        String commit = "{\"requirements\":[],\"updates\":[%s]}";
        for (String update : new String[]{
                "{\"action\":\"set-location\",\"location\":\"" + ROOT + "salaries\"}",
                "{\"action\":\"set-properties\",\"updates\":{\"write.data.path\":\"" + ROOT + "salaries\"}}"}) {
            assertThat(post(TABLES + "/meters", commit.formatted(update))).as(update).isEqualTo(403);
        }
        assertThat(post(TABLES + "/salaries", commit.formatted(""))).isEqualTo(403);
        assertThat(delete(TABLES + "/salaries")).isEqualTo(403);
        assertThat(post(V1 + "/namespaces", "{\"namespace\":[\"" + NS + "\"],\"properties\":{\"location\":\"" + ROOT + "salaries\"}}"))
                .isEqualTo(403);
        Mockito.verify(this.catalog, Mockito.never()).dropTable(any(TableIdentifier.class), Mockito.anyBoolean());
        Mockito.verify(this.catalog, Mockito.never()).loadTable(any(TableIdentifier.class));
        assertThat(this.lake.recorded).isEmpty();
    }

    @Test
    @DisplayName("a module that fails: 503, for a load, a signature and a listing")
    void aFailingModule() {
        // What the platform's own question answers when a module does not.
        this.lake.failure = new graal.systems.core.ServiceUnavailableException("lake access");
        assertThat(get(TABLES + "/meters")).isEqualTo(503);
        graal.systems.core.Error no = new graal.systems.core.Error();
        no.setCode("NO");
        no.setMessage("100% refused to this run");
        this.lake.failure = new graal.systems.core.InternalException(no);
        assertThat(get(TABLES + "/meters")).isEqualTo(403);
        this.lake.failure = new IllegalStateException("gone");
        assertThat(get(TABLES + "/meters")).isEqualTo(503);
        assertThat(sign("GET", KEYS + "meters/data/x.parquet")).isEqualTo(503);
        assertThat(sign("GET", list(NS + "/meters/"))).isEqualTo(503);
    }

    @Test
    @DisplayName("after the switch to Polaris, what this catalog remembers is not what the rules describe: no read at all")
    void restModeServesNoRead() {
        PolarisCatalog polaris = Mockito.mock(PolarisCatalog.class);
        Mockito.when(polaris.rest()).thenReturn(true);
        this.handler.withPolaris(polaris, true);
        assertThat(get(TABLES + "/meters")).isEqualTo(403);
        assertThat(sign("GET", KEYS + "meters/data/x.parquet")).isEqualTo(403);
        assertThat(sign("GET", list(NS + "/meters/"))).isEqualTo(403);
    }

    @Test
    @DisplayName("without a module: served and signed as before, nothing asked, nothing recorded")
    void withoutAModuleNothingChanges() {
        this.lake.governed = false;
        assertThat(get(TABLES + "/salaries")).isEqualTo(200);
        assertThat(sign("GET", KEYS + "salaries/data/x.parquet")).isEqualTo(200);
        assertThat(sign("GET", KEYS + "nothing/x.parquet")).isEqualTo(200);
        assertThat(sign("GET", list(NS + "/"))).isEqualTo(200);
        assertThat(this.lake.asked).isEmpty();
        assertThat(this.lake.readAgain).as("the platform's catalog is not asked either").isEmpty();
        assertThat(this.lake.recorded).isEmpty();
    }

    @Test
    @DisplayName("create: a name nobody has known passes, staged or not, with its commit; a remembered hidden one does not")
    void creations() {
        this.lake.remembered.add("gone");
        this.lake.restricted.add("gone");
        String schema = "\"schema\":{\"type\":\"struct\",\"fields\":[]}";
        String creation = "{\"requirements\":[{\"type\":\"assert-create\"}],\"updates\":[]}";
        // The catalog behind is a mock: what is asserted is that the rules let the request reach it.
        assertThat(post(TABLES, "{\"name\":\"fresh\"," + schema + "}")).isNotIn(403, 503);
        assertThat(post(TABLES, "{\"name\":\"fresh\",\"stage-create\":true," + schema + "}")).isNotIn(403, 503);
        assertThat(post(TABLES + "/fresh", creation)).isNotIn(403, 503);
        assertThat(this.lake.asked).isEmpty();
        assertThat(this.lake.recorded).isEmpty();

        assertThat(post(TABLES, "{\"name\":\"gone\"," + schema + "}")).isEqualTo(403);
        assertThat(post(TABLES, "{\"name\":\"gone\",\"stage-create\":true," + schema + "}")).isEqualTo(403);
        assertThat(post(TABLES + "/gone", creation)).isEqualTo(403);
        assertThat(post(TABLES + "/salaries", creation)).isEqualTo(403);
        // Without assert-create it is not a creation: an unknown name is asked, as for a load.
        assertThat(post(TABLES + "/fresh", "{\"requirements\":[],\"updates\":[]}")).isEqualTo(403);
        assertThat(get(TABLES + "/fresh")).as("no such table, as a client about to create it expects").isEqualTo(404);
    }

    @Test
    @DisplayName("sign: an open answer is believed for a while, for files only; a refusal never is")
    void theOpenAnswerIsKeptForFiles() {
        String file = KEYS + "meters/data/x.parquet";
        assertThat(sign("GET", file)).isEqualTo(200);
        int asked = this.lake.asked.size();
        assertThat(sign("GET", file)).isEqualTo(200);
        assertThat(sign("GET", KEYS + "meters/data/y.parquet")).isEqualTo(200);
        assertThat(this.lake.asked).hasSize(asked);

        this.lake.restricted.add("meters");
        assertThat(sign("GET", file)).as("within the 30 seconds").isEqualTo(200);
        assertThat(get(TABLES + "/meters")).as("a load is always asked").isEqualTo(403);
        assertThat(sign("GET", list(NS + "/meters/"))).as("a listing too").isEqualTo(403);

        assertThat(sign("GET", KEYS + "salaries/data/x.parquet")).isEqualTo(403);
        this.lake.restricted.remove("salaries");
        assertThat(sign("GET", KEYS + "salaries/data/x.parquet")).isEqualTo(200);
    }

    @Test
    @DisplayName("a column added since the last synchronization is in the files: the whole table is judged")
    void aColumnTheCatalogHasNotSeen() {
        this.lake.grown.add("meters");
        assertThat(get(TABLES + "/meters")).isEqualTo(403);
        assertThat(sign("GET", KEYS + "meters/data/x.parquet")).isEqualTo(403);
        assertThat(sign("GET", list(NS + "/meters/"))).isEqualTo(403);
        assertThat(this.lake.recorded).isEmpty();
    }
}
