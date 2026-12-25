package graal.systems.system.iceberg;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.app.bridge.CatalogAccessBridges;
import graal.systems.app.bridge.CatalogBridges;
import graal.systems.app.bridge.InternalCall;
import graal.systems.app.testing.CountingMinio;
import graal.systems.core.Tenant;
import graal.systems.core.date.InstantFactory;
import graal.systems.core.extension.LakeAccessListener;
import graal.systems.core.extension.LakeAccessPolicy;
import graal.systems.core.extension.LakeRestrictions;
import graal.systems.jdbc.cluster.ReplicaTestDatabase;
import graal.systems.meta.adapter.TechnicalCatalogAdapter;
import graal.systems.meta.domain.CatalogSyncManager;
import graal.systems.meta.domain.MetaManager;
import graal.systems.meta.jdbc.R2DbcCatalogSyncRepositoryAdapterImpl;
import graal.systems.meta.jdbc.R2DbcDatabaseRepositoryAdapterImpl;
import graal.systems.meta.jdbc.R2DbcFieldRepositoryAdapterImpl;
import graal.systems.meta.jdbc.R2DbcGlossaryRepositoryAdapterImpl;
import graal.systems.meta.jdbc.R2DbcLayerRepositoryAdapterImpl;
import graal.systems.meta.jdbc.R2DbcTableRepositoryAdapterImpl;
import graal.systems.meta.json.CoreJacksonConfigurer;
import graal.systems.meta.port.CatalogSyncInputPort;
import graal.systems.meta.port.TableAccessInputPort;
import graal.systems.security.rbac.RbacService;
import graal.systems.system.adapter.IcebergTableCatalogAdapter;
import graal.systems.system.adapter.LakeCatalogAdapter;
import graal.systems.system.domain.LakeAccessManager;
import graal.systems.system.port.DataWarehouseManagerInputPort;
import graal.systems.system.port.TenantManagerInputPort;
import io.r2dbc.spi.ConnectionFactories;
import liquibase.integration.spring.SpringLiquibase;
import org.apache.iceberg.DataFile;
import org.apache.iceberg.DataFiles;
import org.apache.iceberg.FileScanTask;
import org.apache.iceberg.HasTableOperations;
import org.apache.iceberg.ManifestFile;
import org.apache.iceberg.ManifestFiles;
import org.apache.iceberg.ManifestWriter;
import org.apache.iceberg.PartitionSpec;
import org.apache.iceberg.Schema;
import org.apache.iceberg.Table;
import org.apache.iceberg.Transaction;
import org.apache.iceberg.catalog.Namespace;
import org.apache.iceberg.catalog.TableIdentifier;
import org.apache.iceberg.exceptions.ForbiddenException;
import org.apache.iceberg.io.CloseableIterable;
import org.apache.iceberg.io.FileIO;
import org.apache.iceberg.io.FileInfo;
import org.apache.iceberg.io.PositionOutputStream;
import org.apache.iceberg.io.SupportsPrefixOperations;
import org.apache.iceberg.jdbc.JdbcCatalog;
import org.apache.iceberg.rest.RESTCatalog;
import org.apache.iceberg.types.Types;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.http.server.reactive.ReactorHttpHandlerAdapter;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.reactive.function.server.HandlerStrategies;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.server.WebFilter;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;
import reactor.core.publisher.Mono;
import reactor.netty.DisposableServer;
import reactor.netty.http.server.HttpServer;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import tools.jackson.databind.json.JsonMapper;

import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;

/**
 * ADR 0136 in {@code jdbc} mode, the default of the chart, end to end: graal-api's own Iceberg catalog on a REAL PostgreSQL
 * and a REAL S3 (MinIO), opened by Iceberg's REST client — the one Spark embeds — which holds no storage key. What the
 * platform knows of the tables, dropped ones included, is in its own catalog ({@code s_meta}), real too and written as the
 * application writes it. Only the add-on module is one of ours. {@link IcebergRestHandlerLakeTest} tries every spelling of
 * a request; here, what a program does with the client it has.
 */
@org.testcontainers.junit.jupiter.Testcontainers(disabledWithoutDocker = true)
class IcebergRestHandlerOnPostgresAndS3Test {

    private static final String TENANT = "energie-demo";
    private static final String NS = "t_energie_demo";
    private static final String BUCKET = "graal-iceberg";
    private static final String ROOT = "s3://" + BUCKET + "/" + NS + "/";
    /** What the SQL engine adds to the name of a table to make its directory. */
    private static final String UNIQUE = "-0123456789abcdef0123456789abcdef";
    private static final Schema SCHEMA = new Schema(
            Types.NestedField.required(1, "region", Types.StringType.get()),
            Types.NestedField.optional(2, "amount", Types.LongType.get()));
    private static final PartitionSpec BY_REGION = PartitionSpec.builderFor(SCHEMA).identity("region").build();

    /** The module: it hides a column of these tables, and all of a table the platform's catalog does not know. */
    private static final Set<String> HIDDEN = ConcurrentHashMap.newKeySet();
    /** What the module is told of: {@code "<run> <table>"}. */
    private static final List<String> OPENINGS = new CopyOnWriteArrayList<>();
    /** What graal-api did not serve: {@code "<status> <method> <path>"}. */
    private static final List<String> REFUSALS = new CopyOnWriteArrayList<>();

    private static GenericContainer<?> minio;
    private static ReplicaTestDatabase db;
    private static DisposableServer server;
    private static IcebergCatalogs catalogs;
    /** What the SQL engine does: it writes the catalog and the files by itself, graal-api sees none of it pass. */
    private static JdbcCatalog engine;
    /** A run whose identity may write the lake, and one that may only read it. */
    private static RESTCatalog writer;
    private static RESTCatalog reader;
    private static final Tenant ORGANIZATION = new Tenant();

    @BeforeAll
    @SuppressWarnings("resource")
    static void start() throws Exception {
        ORGANIZATION.setId(TENANT);
        minio = new GenericContainer<>(DockerImageName.parse(CountingMinio.IMAGE))
                .withEnv(Map.of("MINIO_ROOT_USER", CountingMinio.ACCESS_KEY, "MINIO_ROOT_PASSWORD", CountingMinio.SECRET_KEY))
                .withCommand("server", "/data")
                .withExposedPorts(9000)
                .waitingFor(Wait.forHttp("/minio/health/live").forPort(9000).withStartupTimeout(Duration.ofMinutes(2)));
        minio.start();
        String s3 = "http://" + ("localhost".equals(minio.getHost()) ? "127.0.0.1" : minio.getHost()) + ":" + minio.getMappedPort(9000);
        try (S3Client root = S3Client.builder().endpointOverride(URI.create(s3)).region(Region.US_EAST_1).forcePathStyle(true)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(CountingMinio.ACCESS_KEY, CountingMinio.SECRET_KEY)))
                .httpClient(UrlConnectionHttpClient.create()).build()) {
            root.createBucket(b -> b.bucket(BUCKET));
        }
        db = ReplicaTestDatabase.create("iceberg_facade");

        AtomicReference<ReactorHttpHandlerAdapter> adapter = new AtomicReference<>();
        server = HttpServer.create().host("127.0.0.1").port(0).handle((request, response) -> adapter.get().apply(request, response)).bindNow();
        String api = "http://127.0.0.1:" + server.port();
        catalogs = new IcebergCatalogs(new IcebergSettings(db.jdbcUrl, db.user, db.password, "graal", "s3://" + BUCKET + "/", s3, s3,
                "us-east-1", CountingMinio.ACCESS_KEY, CountingMinio.SECRET_KEY, api));
        Map<String, String> own = new HashMap<>(catalogs.properties());
        own.put("jdbc.init-catalog-tables", "true");
        engine = new JdbcCatalog();
        engine.initialize("graal", own);
        engine.createNamespace(Namespace.of(NS));
        adapter.set(new ReactorHttpHandlerAdapter(RouterFunctions.toHttpHandler(new IcebergRestConfig().icebergRestRouterFunction(handler()),
                HandlerStrategies.builder().webFilter(asTheRun()).build())));
        writer = run(api, "writer");
        reader = run(api, "reader");
    }

    private static RESTCatalog run(String api, String name) {
        RESTCatalog run = new RESTCatalog();
        run.initialize("graal", Map.of("uri", api + "/iceberg/" + TENANT, "token", "grt1.x." + name,
                "io-impl", "org.apache.iceberg.aws.s3.S3FileIO", "http-client.type", "urlconnection"));
        return run;
    }

    /** The security chain: who the token stands for. And the refusals, seen from outside. */
    private static WebFilter asTheRun() {
        return (exchange, chain) -> {
            String name = exchange.getRequest().getHeaders().getFirst("Authorization").endsWith("writer") ? "writer" : "reader";
            ServerHttpResponse response = exchange.getResponse();
            response.beforeCommit(() -> Mono.fromRunnable(() -> {
                if (response.getStatusCode() != null && response.getStatusCode().isError()) {
                    REFUSALS.add(response.getStatusCode().value() + " " + exchange.getRequest().getMethod() + " " + exchange.getRequest().getPath());
                }
            }));
            return chain.filter(exchange).contextWrite(ReactiveSecurityContextHolder.withAuthentication(RunTokenAuthenticator.authenticationOf(
                    new RunTokens.Claims(TENANT, "job-1", name, "identity-of-the-" + name, Instant.now()), "grt1.x.y", Instant.now())));
        };
    }

    private static IcebergRestHandler handler() throws Exception {
        TenantManagerInputPort tenants = Mockito.mock(TenantManagerInputPort.class);
        Mockito.when(tenants.findTenantById(anyString())).thenReturn(Mono.just(ORGANIZATION));
        RbacService rbac = Mockito.mock(RbacService.class);
        Mockito.when(rbac.doIfPermission(any(Tenant.class), anyString(), anyString(), anyString(), org.mockito.ArgumentMatchers.<Mono<Object>>any()))
                .thenAnswer(i -> i.getArgument(4));
        Mockito.when(rbac.hasPermission(any(Tenant.class), anyString(), anyString(), anyString())).thenAnswer(i -> ReactiveSecurityContextHolder.getContext()
                .map(c -> "writer".equals(((Jwt) c.getAuthentication().getPrincipal()).getClaimAsString("graal_run"))));
        return new IcebergRestHandler(catalogs, rbac, tenants).withIsolation(null, false).withLakeFiles(lakeFiles(rbac));
    }

    /** The rules, on the platform's own catalog, as the application puts them together. */
    private static LakeFiles lakeFiles(RbacService rbac) throws Exception {
        db.execute("CREATE SCHEMA IF NOT EXISTS s_meta");
        SpringLiquibase liquibase = new SpringLiquibase();
        liquibase.setResourceLoader(new DefaultResourceLoader());
        liquibase.setDataSource(db.dataSource());
        liquibase.setChangeLog("classpath:/db/changelog/db.changelog-meta-master.xml");
        liquibase.setDefaultSchema("s_meta");
        liquibase.setLiquibaseSchema("s_meta");
        liquibase.setContexts("graal");
        liquibase.afterPropertiesSet();
        DatabaseClient client = DatabaseClient.create(ConnectionFactories.get(db.r2dbcUrl.replaceFirst("//", "//" + db.user + ":" + db.password + "@")));
        JsonMapper.Builder json = JsonMapper.builder();
        CoreJacksonConfigurer.configure(json);
        JsonMapper mapper = json.build();
        InstantFactory now = () -> Instant.now().truncatedTo(ChronoUnit.MILLIS);
        var layers = new R2DbcLayerRepositoryAdapterImpl(client, mapper);
        var databases = new R2DbcDatabaseRepositoryAdapterImpl(client, mapper);
        var tables = new R2DbcTableRepositoryAdapterImpl(client, mapper);
        var fields = new R2DbcFieldRepositoryAdapterImpl(client, mapper);

        StaticListableBeanFactory beans = new StaticListableBeanFactory();
        beans.addBean("rbacService", rbac);
        beans.addBean("internalCall", new InternalCall("", "graal-internal", "platform-admin"));
        beans.addBean("icebergTableListing", new IcebergTableListing(catalogs));
        beans.addBean("technical", new CatalogBridges(beans.getBeanProvider(IcebergTableCatalogAdapter.class),
                Mockito.mock(DataWarehouseManagerInputPort.class), beans.getBean(InternalCall.class), rbac, "iceberg").metaTechnicalCatalogBridge());
        beans.addBean("synchronization", new CatalogSyncManager(beans.getBeanProvider(TechnicalCatalogAdapter.class), layers, databases, tables, fields,
                new R2DbcCatalogSyncRepositoryAdapterImpl(client, mapper), rbac, now));
        beans.addBean("meta", new MetaManager(layers, databases, tables, fields, now, rbac, new R2DbcGlossaryRepositoryAdapterImpl(client, mapper)));
        LakeCatalogAdapter catalog = new CatalogAccessBridges().systemLakeCatalogBridge(beans.getBeanProvider(TableAccessInputPort.class),
                beans.getBeanProvider(CatalogSyncInputPort.class), beans.getBeanProvider(RbacService.class), beans.getBeanProvider(InternalCall.class));
        beans.addBean("lakeCatalog", catalog);
        beans.addBean("policy", (LakeAccessPolicy) (who, table) -> Mono.just(table.tableId() == null || HIDDEN.contains(table.engine().name())
                ? new LakeRestrictions(List.of(), Map.of("amount", "NULL")) : LakeRestrictions.NONE));
        beans.addBean("listener", (LakeAccessListener) access -> Mono.fromRunnable(() -> OPENINGS.add(access.runId() + " " + access.table().name())));
        LakeAccessManager rules = new LakeAccessManager(beans.getBeanProvider(LakeCatalogAdapter.class), beans.getBeanProvider(LakeAccessPolicy.class),
                beans.getBeanProvider(LakeAccessListener.class));
        return new LakeFiles(() -> rules, () -> catalog, "iceberg");
    }

    @AfterAll
    static void stop() throws Exception {
        for (AutoCloseable closed : new AutoCloseable[]{writer, reader, engine}) {
            if (closed != null) {
                closed.close();
            }
        }
        if (server != null) {
            server.disposeNow();
        }
        if (minio != null) {
            minio.stop();
        }
    }

    @BeforeEach
    void nothingHidden() {
        HIDDEN.clear();
        OPENINGS.clear();
        REFUSALS.clear();
    }

    private static TableIdentifier named(String table) {
        return TableIdentifier.of(NS, table);
    }

    private static Table create(RESTCatalog run, String name) {
        return run.buildTable(named(name), SCHEMA).withPartitionSpec(BY_REGION).create();
    }

    /** One data file, whose partition is in its name, committed. Its content is only bytes: nobody parses it here. */
    private static DataFile append(Table table, String region) throws Exception {
        byte[] content = ("rows of " + region).getBytes(StandardCharsets.UTF_8);
        String path = table.location() + "/data/region=" + region + "/" + System.nanoTime() + ".parquet";
        try (PositionOutputStream out = table.io().newOutputFile(path).create()) {
            out.write(content);
        }
        DataFile file = DataFiles.builder(table.spec()).withPath(path).withPartitionPath("region=" + region)
                .withFileSizeInBytes(content.length).withRecordCount(1).build();
        table.newAppend().appendFile(file).commit();
        return file;
    }

    private static Table writtenByTheEngine(String name, String location) throws Exception {
        Table table = engine.buildTable(named(name), SCHEMA).withLocation(location).withPartitionSpec(BY_REGION).create();
        append(table, "north");
        return table;
    }

    private static String dataOf(Table table) {
        return table.currentSnapshot().addedDataFiles(table.io()).iterator().next().location();
    }

    /** The file access a program gets with a table it may read: it signs whatever name the program knows. */
    private static FileIO filesOf(RESTCatalog run, String openTable) throws Exception {
        append(create(writer, openTable), "south");
        return run.loadTable(named(openTable)).io();
    }

    private static String read(FileIO io, String path) throws Exception {
        try (InputStream in = io.newInputFile(path).newStream()) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static List<String> list(FileIO io, String prefix) {
        List<String> names = new ArrayList<>();
        for (FileInfo file : ((SupportsPrefixOperations) io).listPrefix(prefix)) {
            names.add(file.location());
        }
        return names;
    }

    /** Refused by graal-api, and why: not by the storage, nor by an accident on the way. */
    private static void assertRefused(String why, ThrowingCallable read) {
        assertThat(catchThrowable(read)).as(why).isNotNull().hasStackTraceContaining("ForbiddenException").hasStackTraceContaining(why);
    }

    @Test
    @DisplayName("a run without any storage key creates, fills and reads a table through graal-api, and the reading is recorded")
    void anOpenTable() throws Exception {
        Table meters = create(writer, "meters");
        append(meters, "north");
        append(meters, "south");

        Table read = reader.loadTable(named("meters"));
        List<String> contents = new ArrayList<>();
        try (CloseableIterable<FileScanTask> tasks = read.newScan().planFiles()) {
            for (FileScanTask task : tasks) {
                contents.add(read(read.io(), task.file().location()));
            }
        }
        assertThat(contents).containsExactlyInAnyOrder("rows of north", "rows of south");
        assertThat(OPENINGS).filteredOn("reader meters"::equals).as("one opening, not one per file").hasSize(1);
        assertThat(REFUSALS).isEmpty();
        // The engine sees the same table: one catalog, not two.
        assertThat(engine.loadTable(named("meters")).currentSnapshot().snapshotId()).isEqualTo(read.currentSnapshot().snapshotId());
    }

    @Test
    @DisplayName("a table born of a query, as Spark creates one: its files are written before it exists, it is read right after, nothing is refused")
    void aTableBornOfAQuery() throws Exception {
        Transaction creation = writer.buildTable(named("born"), SCHEMA).withPartitionSpec(BY_REGION).createTransaction();
        DataFile file = append(creation.table(), "north");
        assertThat(read(creation.table().io(), file.location())).as("read back by its writer, as some clients do").isEqualTo("rows of north");
        creation.commitTransaction();
        assertThat(read(reader.loadTable(named("born")).io(), file.location())).isEqualTo("rows of north");
        assertThat(REFUSALS).isEmpty();
    }

    @Test
    @DisplayName("a hidden table: not loaded, none of its files read by who knows their names, and no listing that shows them")
    void aHiddenTable() throws Exception {
        Table salaries = writtenByTheEngine("salaries", ROOT + "salaries");
        HIDDEN.add("salaries");
        List<String> files = List.of(dataOf(salaries), salaries.currentSnapshot().manifestListLocation(),
                ((HasTableOperations) salaries).operations().current().metadataFileLocation());
        for (RESTCatalog run : List.of(reader, writer)) {
            assertThatThrownBy(() -> run.loadTable(named("salaries"))).isInstanceOf(ForbiddenException.class).hasMessageContaining("cleared");
            FileIO io = filesOf(run, run == reader ? "open_to_the_reader" : "open_to_the_writer");
            for (String file : files) {
                assertRefused("cleared", () -> read(io, file));
            }
            for (String prefix : List.of(ROOT + "salaries/", ROOT + "salaries/data/region=")) {
                assertRefused("cleared", () -> list(io, prefix));
            }
            for (String prefix : List.of(ROOT, ROOT + "sal")) {
                assertRefused("it is not the directory of a table", () -> list(io, prefix));
            }
        }
        assertThat(OPENINGS).noneMatch(opening -> opening.endsWith(" salaries"));

        // The same calls once nothing is hidden: it was the rule, not the path.
        HIDDEN.clear();
        FileIO io = reader.loadTable(named("open_to_the_reader")).io();
        assertThat(read(io, files.get(0))).isEqualTo("rows of north");
        assertThat(list(io, ROOT + "salaries/")).containsAll(files).allMatch(name -> name.startsWith(ROOT + "salaries/"));
    }

    @Test
    @DisplayName("a table another run created a moment ago is read at once, by a run that may only read the lake")
    void aTableOfAMomentAgo() throws Exception {
        FileIO io = filesOf(reader, "before");
        assertRefused("it is the file of no table", () -> read(io, ROOT + "late/data/region=north/1.parquet"));
        DataFile file = append(create(writer, "late"), "north");
        assertThat(read(io, file.location())).isEqualTo("rows of north");
        assertThat(OPENINGS).contains("reader late");
    }

    @Test
    @DisplayName("a table the platform's catalog has never seen, in a directory the engine made: its files open once it is known, if nothing of it is hidden")
    void aTableTheCatalogHasNeverSeen() throws Exception {
        FileIO io = filesOf(reader, "known");
        String made = dataOf(writtenByTheEngine("made", ROOT + "made" + UNIQUE));
        String secret = dataOf(writtenByTheEngine("secret", ROOT + "secret" + UNIQUE));
        HIDDEN.add("secret");
        for (String file : List.of(made, secret)) {
            assertRefused("it is the file of no table", () -> read(io, file));
        }
        assertThat(read(reader.loadTable(named("made")).io(), made)).isEqualTo("rows of north");
        assertThatThrownBy(() -> reader.loadTable(named("secret"))).isInstanceOf(ForbiddenException.class).hasMessageContaining("cleared");
        assertRefused("cleared", () -> read(io, secret));
    }

    @Test
    @DisplayName("DROP TABLE … PURGE as Spark does it, while another run writes: the files of the dropped table are read, then deleted")
    void purge() throws Exception {
        append(create(writer, "temporary"), "north");
        Table loaded = writer.loadTable(named("temporary"));
        assertThat(writer.dropTable(named("temporary"), false)).isTrue();
        append(create(writer, "busy"), "south");

        assertThat(loaded.io().newInputFile(((HasTableOperations) loaded).operations().current().metadataFileLocation()).exists()).isTrue();
        List<String> files = list(loaded.io(), ROOT + "temporary/");
        assertThat(files).hasSizeGreaterThanOrEqualTo(5);
        for (String file : files) {
            assertThat(read(loaded.io(), file)).isNotEmpty();
            loaded.io().deleteFile(file);
        }
        assertThat(list(loaded.io(), ROOT + "temporary/")).isEmpty();
        assertThat(REFUSALS).isEmpty();
    }

    @Test
    @DisplayName("what a dropped hidden table left is not read, not listed, and not taken over by a table created in its place")
    void leftoversOfADroppedTable() throws Exception {
        FileIO io = filesOf(writer, "beside");
        Map<String, String> left = Map.of("orders", ROOT + "orders" + UNIQUE, "ledger", ROOT + "old/ledger");
        HIDDEN.addAll(left.keySet());
        List<String> files = new ArrayList<>();
        for (Map.Entry<String, String> table : left.entrySet()) {
            files.add(dataOf(writtenByTheEngine(table.getKey(), table.getValue())));
            assertThatThrownBy(() -> reader.loadTable(named(table.getKey()))).hasMessageContaining("cleared");
            assertThat(engine.dropTable(named(table.getKey()), false)).isTrue();
        }
        for (String name : List.of("orders" + UNIQUE, "old", "orders", "ledger")) {
            assertThatThrownBy(() -> create(writer, name)).as(name).isInstanceOf(ForbiddenException.class);
            assertThatThrownBy(() -> writer.buildTable(named(name), SCHEMA).createTransaction()).as(name).isInstanceOf(ForbiddenException.class);
        }
        files.forEach(file -> assertRefused("cleared", () -> read(io, file)));
        left.values().forEach(directory -> assertRefused("cleared", () -> list(io, directory + "/")));
        assertRefused("it is not the directory of a table", () -> list(io, ROOT + "old/"));

        // Nothing hidden: they are read, dropped or not.
        HIDDEN.clear();
        for (String file : files) {
            assertThat(read(io, file)).isEqualTo("rows of north");
        }
    }

    @Test
    @DisplayName("a commit that names the files of a hidden table opens nothing of it, nor do the statistics the platform reads by itself")
    void aCommitThatNamesTheFilesOfAnotherTable() throws Exception {
        Table payroll = writtenByTheEngine("payroll", ROOT + "payroll");
        HIDDEN.add("payroll");
        DataFile file = payroll.currentSnapshot().addedDataFiles(payroll.io()).iterator().next();
        ManifestWriter<DataFile> bounds = ManifestFiles.write(2, payroll.spec(), payroll.io().newOutputFile(ROOT + "payroll/metadata/1-m0.avro"), null);
        bounds.add(file);
        bounds.close();
        ManifestFile manifest = bounds.toManifestFile();

        Table own = create(writer, "own");
        own.newAppend().appendFile(file).commit();
        assertRefused("cleared", () -> read(writer.loadTable(named("own")).io(), file.location()));

        IcebergTableListing governed = new IcebergTableListing(catalogs, null, () -> true);
        assertThat(governed.statistics(ORGANIZATION, "own").block().recordCount()).isEqualTo(1);
        own.newFastAppend().appendManifest(manifest).commit();
        assertThatThrownBy(() -> governed.statistics(ORGANIZATION, "own").block()).isInstanceOf(ForbiddenException.class)
                .hasMessageContaining(manifest.path());
        assertThat(new IcebergTableListing(catalogs).statistics(ORGANIZATION, "own").block().recordCount()).as("without a module").isEqualTo(2);
    }

    @Test
    @DisplayName("many runs at once, on a table the platform's catalog has never seen: all of them load it")
    void manyRunsAtOnce() throws Exception {
        writtenByTheEngine("crowd", ROOT + "crowd");
        try (ExecutorService runs = Executors.newVirtualThreadPerTaskExecutor()) {
            for (Future<Table> loaded : IntStream.range(0, 12).mapToObj(i -> runs.submit(() -> reader.loadTable(named("crowd")))).toList()) {
                assertThat(loaded.get().location()).isEqualTo(ROOT + "crowd");
            }
        }
        assertThat(REFUSALS).isEmpty();
    }
}
