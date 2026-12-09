package graal.systems.system.iceberg;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.app.testing.CountingMinio;
import org.apache.iceberg.DataFiles;
import org.apache.iceberg.FileFormat;
import org.apache.iceberg.PartitionSpec;
import org.apache.iceberg.Schema;
import org.apache.iceberg.Table;
import org.apache.iceberg.catalog.Namespace;
import org.apache.iceberg.catalog.TableIdentifier;
import org.apache.iceberg.rest.RESTCatalog;
import org.apache.iceberg.types.Types;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * LA preuve de #446 (ADR 0117), sur le VRAI Polaris 1.8.0 limité à un CPU comme dans le chart, et un vrai S3
 * (MinIO) : le locataire A supprime trois tables de 1 300 fichiers AVEC purge pendant que le locataire B commite en
 * continu sur sa table (un chargement + un ajout toutes les 200 ms). On compte les opérations de B.
 *
 * <ul>
 *   <li><strong>avant</strong> — ce que graal faisait jusqu'ici : catalogue en {@code drop-with-purge=true}, la purge
 *       part chez Polaris. Attendu, et mesuré : B échoue (pool S3 de Polaris épuisé, {@code CLOSE_WAIT}) ;</li>
 *   <li><strong>après</strong> — le correctif : catalogue en {@link PolarisCatalog#DROP_WITH_PURGE_VALUE} (Polaris
 *       refuse la purge : 403), DROP réécrit comme le relais le réécrit ({@link IcebergPolarisRelay#withoutPurge}),
 *       purge en file puis faite par {@link IcebergPurgeWorker} et {@link IcebergTablePurger} (client S3 propre,
 *       débit plafonné). Attendu : 0 échec de B, et les fichiers de A effacés.</li>
 * </ul>
 * <p>Lourd (deux Polaris, ~4 min) : lancé par {@code dev/smoke/purge-isolee.sh}, sauté sans
 * {@code GRAAL_TEST_PURGE_ISOLATION=1}. Rapport chiffré sur la sortie et dans {@code dev/data/purge-isolee/}.</p>
 */
@EnabledIfEnvironmentVariable(named = "GRAAL_TEST_PURGE_ISOLATION", matches = "1")
class IcebergPurgeIsolationLiveTest {

    static final String POLARIS_IMAGE = System.getenv().getOrDefault("GRAAL_TEST_POLARIS_IMAGE", "apache/polaris:1.8.0");
    static final String ROOT_SECRET = "polaris-root-live-test";
    static final int TABLES = Integer.parseInt(System.getenv().getOrDefault("GRAAL_TEST_PURGE_TABLES", "3"));
    static final int FILES = Integer.parseInt(System.getenv().getOrDefault("GRAAL_TEST_PURGE_FILES", "1300"));
    static final Duration BASELINE = Duration.ofSeconds(10);
    static final Duration OBSERVE = Duration.ofSeconds(Long.parseLong(System.getenv().getOrDefault("GRAAL_TEST_PURGE_OBSERVE_S", "75")));
    static final Duration OP_TIMEOUT = Duration.ofSeconds(15);
    static final Schema SCHEMA = new Schema(Types.NestedField.optional(1, "k", Types.LongType.get()));
    private static final JsonMapper JSON = JsonMapper.builder().build();

    /** Une opération de B : début, réussite, durée, erreur. */
    record Op(Instant at, boolean ok, long millis, String error) {
    }

    /** Le bilan d'un scénario. */
    record Report(String scenario, int okBefore, int koBefore, int okAfter, int koAfter, long p95After, int closeWait,
                  int poolTimeouts, long objectsLeft, List<String> errors) {
        String line() {
            return String.format(Locale.ROOT, "%-6s | B avant : %d ok / %d ko | B pendant/après : %d ok / %d ko (p95 %d ms) | "
                            + "CLOSE_WAIT Polaris→S3 : %d | « Timeout waiting for connection from pool » : %d | objets de A restants : %d",
                    this.scenario, this.okBefore, this.koBefore, this.okAfter, this.koAfter, this.p95After, this.closeWait,
                    this.poolTimeouts, this.objectsLeft);
        }
    }

    @Test
    @DisplayName("#446 : la purge de A par Polaris met B en échec ; la purge par graal-api, non")
    void aPurgeOfOneTenantNoLongerStarvesAnother() throws Exception {
        List<Report> reports = new ArrayList<>();
        try (Network network = Network.newNetwork()) {
            reports.add(scenario(network, "avant", "true"));
            reports.add(scenario(network, "après", PolarisCatalog.DROP_WITH_PURGE_VALUE));
        }
        StringBuilder text = new StringBuilder("#446 — Polaris " + POLARIS_IMAGE + " --cpus=1, " + TABLES + " tables × " + FILES
                + " fichiers purgées, B commite toutes les 200 ms (" + Instant.now() + ")\n");
        reports.forEach(r -> text.append(r.line()).append('\n').append("       erreurs de B : ").append(r.errors()).append('\n'));
        System.out.println(text);
        Path out = Path.of(System.getProperty("user.dir")).resolve("../../dev/data/purge-isolee").normalize();
        try {
            Files.createDirectories(out);
            Files.writeString(out.resolve("rapport-" + Instant.now().toString().replace(':', '-') + ".txt"), text);
        } catch (IOException e) {
            System.out.println("rapport non écrit : " + e);
        }

        Report before = reports.get(0);
        Report after = reports.get(1);
        assertThat(before.koBefore()).as("avant : B sain avant la purge").isZero();
        assertThat(before.koAfter()).as("avant : la purge de A par Polaris met B en échec (#446)").isPositive();
        assertThat(after.koBefore()).as("après : B sain avant la purge").isZero();
        assertThat(after.koAfter()).as("après : la purge de A par graal-api ne prive pas B").isZero();
        assertThat(after.okAfter()).as("après : B a travaillé pendant la purge").isGreaterThan(50);
        assertThat(after.objectsLeft()).as("après : les fichiers de A sont effacés").isZero();
        assertThat(after.poolTimeouts()).isZero();
    }

    @SuppressWarnings("resource")
    private Report scenario(Network network, String name, String dropWithPurge) throws Exception {
        String minioAlias = "minio-" + name.replace("è", "e");
        try (GenericContainer<?> minio = new GenericContainer<>(DockerImageName.parse(CountingMinio.IMAGE))
                .withNetwork(network).withNetworkAliases(minioAlias)
                .withEnv(Map.of("MINIO_ROOT_USER", CountingMinio.ACCESS_KEY, "MINIO_ROOT_PASSWORD", CountingMinio.SECRET_KEY))
                .withCommand("server", "/data").withExposedPorts(9000)
                .waitingFor(Wait.forHttp("/minio/health/live").forPort(9000).withStartupTimeout(Duration.ofMinutes(2)));
             GenericContainer<?> polaris = new GenericContainer<>(DockerImageName.parse(POLARIS_IMAGE))
                     .withNetwork(network)
                     .withEnv(Map.of("POLARIS_BOOTSTRAP_CREDENTIALS", "POLARIS,root," + ROOT_SECRET,
                             "AWS_ACCESS_KEY_ID", CountingMinio.ACCESS_KEY, "AWS_SECRET_ACCESS_KEY", CountingMinio.SECRET_KEY,
                             "AWS_REGION", "us-east-1", "JAVA_MAX_MEM_RATIO", "60"))
                     // La limite du chart (polaris.resources.limits : 1 CPU, 1 Gi) : un seul porteur de fils virtuels.
                     .withCreateContainerCmdModifier(cmd -> cmd.getHostConfig().withNanoCPUs(1_000_000_000L).withMemory(1024L * 1024 * 1024))
                     .withExposedPorts(8181, 8182)
                     .waitingFor(Wait.forHttp("/q/health/ready").forPort(8182).withStartupTimeout(Duration.ofMinutes(3)))) {
            minio.start();
            polaris.start();
            String host = "localhost".equals(minio.getHost()) ? "127.0.0.1" : minio.getHost();
            String s3Host = "http://" + host + ":" + minio.getMappedPort(9000);
            String polarisUrl = "http://" + host + ":" + polaris.getMappedPort(8181);
            S3Client root = S3Client.builder().endpointOverride(URI.create(s3Host)).region(Region.US_EAST_1)
                    .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(CountingMinio.ACCESS_KEY, CountingMinio.SECRET_KEY)))
                    .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build())
                    .httpClient(UrlConnectionHttpClient.create()).build();
            root.createBucket(r -> r.bucket("lake"));
            Admin admin = new Admin(polarisUrl);
            admin.createCatalog(s3Host, "http://" + minioAlias + ":9000", dropWithPurge);

            try (RESTCatalog catalog = new RESTCatalog()) {
                catalog.initialize("graal", Map.ofEntries(
                        Map.entry("uri", polarisUrl + "/api/catalog"), Map.entry("warehouse", "graal"),
                        Map.entry("credential", "root:" + ROOT_SECRET), Map.entry("scope", "PRINCIPAL_ROLE:ALL"),
                        Map.entry("io-impl", "org.apache.iceberg.aws.s3.S3FileIO"), Map.entry("s3.endpoint", s3Host),
                        Map.entry("s3.path-style-access", "true"), Map.entry("s3.access-key-id", CountingMinio.ACCESS_KEY),
                        Map.entry("s3.secret-access-key", CountingMinio.SECRET_KEY), Map.entry("client.region", "us-east-1"),
                        // graal-api n'embarque que le client HTTP du JDK pour le SDK AWS (pas apache-client).
                        Map.entry("http-client.type", "urlconnection"),
                        Map.entry("rest.client.socket-timeout-ms", "15000"), Map.entry("rest.client.connection-timeout-ms", "5000")));
                catalog.createNamespace(Namespace.of("t_a"));
                catalog.createNamespace(Namespace.of("t_b"));
                List<TableIdentifier> big = new ArrayList<>();
                for (int t = 0; t < TABLES; t++) {
                    big.add(bigTable(catalog, root, TableIdentifier.of("t_a", "big_" + t)));
                }
                long objectsOfA = count(root, "t_a/");
                TableIdentifier victim = TableIdentifier.of("t_b", "victim");
                catalog.createTable(victim, SCHEMA, PartitionSpec.unpartitioned(), Map.of());

                ConcurrentLinkedQueue<Op> ops = new ConcurrentLinkedQueue<>();
                AtomicBoolean stop = new AtomicBoolean();
                Thread loop = Thread.ofPlatform().name("locataire-b").start(() -> victimLoop(catalog, victim, ops, stop));
                Thread.sleep(BASELINE.toMillis());
                Instant purgeAt = Instant.now();
                Thread purgeThread = null;
                if ("true".equals(dropWithPurge)) {
                    for (TableIdentifier id : big) {
                        assertThat(admin.drop(id, "purgeRequested=true")).as("Polaris accepte la purge").isEqualTo(204);
                    }
                } else {
                    // Polaris refuse toute purge, quel que soit le client.
                    assertThat(admin.drop(big.get(0), "purgeRequested=true")).as("Polaris refuse la purge (ADR 0117)").isEqualTo(403);
                    InMemoryStore store = new InMemoryStore();
                    for (TableIdentifier id : big) {
                        JsonNode loaded = admin.load(id);
                        // Le relais : DROP sans purge sous le jeton du client, puis la purge en file.
                        assertThat(admin.drop(id, IcebergPolarisRelay.withoutPurge("purgeRequested=true"))).isEqualTo(204);
                        store.enqueue("a", id.toString(), loaded.path("metadata-location").asString(""),
                                loaded.path("metadata").path("location").asString(""), "test", Instant.now()).block();
                    }
                    // Le locataire de l'emplacement : t_a = TenantSchemas.of("a").
                    IcebergPurgeSettings settings = IcebergPurgeSettings.defaults();
                    IcebergTablePurger purger = new IcebergTablePurger(settings, "lake", "", IcebergTablePurger.stsScoped(
                            new PolarisSettings.Storage("lake", "", s3Host, s3Host, "us-east-1", "", "", CountingMinio.ACCESS_KEY,
                                    CountingMinio.SECRET_KEY)));
                    IcebergPurgeWorker worker = new IcebergPurgeWorker(store, purger, settings, () -> true);
                    purgeThread = Thread.ofPlatform().name("purge-graal").start(() -> {
                        while (worker.once().block() != null) {
                            // une purge par pas
                        }
                    });
                }
                Thread.sleep(OBSERVE.toMillis());
                stop.set(true);
                loop.join(OP_TIMEOUT.toMillis() * 2);
                if (purgeThread != null) {
                    purgeThread.join(Duration.ofMinutes(2).toMillis());
                }
                List<Op> all = new ArrayList<>(ops);
                List<Op> before = all.stream().filter(o -> o.at().isBefore(purgeAt)).toList();
                List<Op> after = all.stream().filter(o -> !o.at().isBefore(purgeAt)).toList();
                List<Long> lat = after.stream().filter(Op::ok).map(Op::millis).sorted().toList();
                String logs = polaris.getLogs();
                int poolTimeouts = logs.split("Timeout waiting for connection from pool", -1).length - 1;
                long left = count(root, "t_a/");
                System.out.printf(Locale.ROOT, "%s : objets de A avant purge %d, restants %d%n", name, objectsOfA, left);
                return new Report(name, (int) before.stream().filter(Op::ok).count(), (int) before.stream().filter(o -> !o.ok()).count(),
                        (int) after.stream().filter(Op::ok).count(), (int) after.stream().filter(o -> !o.ok()).count(),
                        lat.isEmpty() ? -1 : lat.get(Math.min(lat.size() - 1, (int) (lat.size() * 0.95))), closeWait(polaris),
                        poolTimeouts, left, after.stream().filter(o -> !o.ok()).map(Op::error).distinct().limit(3).toList());
            }
        }
    }

    /** {@code FILES} objets de données dans UN manifeste (un seul ajout), comme les tables de #446. */
    private static TableIdentifier bigTable(RESTCatalog catalog, S3Client root, TableIdentifier id) throws Exception {
        Table t = catalog.createTable(id, SCHEMA, PartitionSpec.unpartitioned(), Map.of());
        String location = t.location().replaceFirst("^s3://lake/", "");
        List<String> keys = IntStream.range(0, FILES).mapToObj(i -> location + "/data/" + i + "-" + UUID.randomUUID() + ".parquet").toList();
        try (ExecutorService pool = Executors.newFixedThreadPool(16)) {
            List<Future<?>> puts = new ArrayList<>();
            for (String key : keys) {
                puts.add(pool.submit(() -> root.putObject(r -> r.bucket("lake").key(key), RequestBody.fromString("x"))));
            }
            for (Future<?> f : puts) {
                f.get();
            }
        }
        var append = t.newFastAppend();
        keys.forEach(k -> append.appendFile(DataFiles.builder(PartitionSpec.unpartitioned()).withPath("s3://lake/" + k)
                .withFileSizeInBytes(1).withRecordCount(1).withFormat(FileFormat.PARQUET).build()));
        append.commit();
        return id;
    }

    /** B : un chargement et un ajout toutes les 200 ms ; une opération qui dépasse {@link #OP_TIMEOUT} est un échec. */
    private static void victimLoop(RESTCatalog catalog, TableIdentifier victim, ConcurrentLinkedQueue<Op> ops, AtomicBoolean stop) {
        try (ExecutorService pool = Executors.newCachedThreadPool()) {
            int n = 0;
            while (!stop.get()) {
                int i = n++;
                Instant at = Instant.now();
                long start = System.nanoTime();
                Future<?> f = pool.submit(() -> {
                    Table t = catalog.loadTable(victim);
                    t.newFastAppend().appendFile(DataFiles.builder(PartitionSpec.unpartitioned())
                            .withPath(t.location() + "/data/b-" + i + ".parquet").withFileSizeInBytes(1).withRecordCount(1)
                            .withFormat(FileFormat.PARQUET).build()).commit();
                });
                try {
                    f.get(OP_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
                    ops.add(new Op(at, true, (System.nanoTime() - start) / 1_000_000, null));
                } catch (java.util.concurrent.TimeoutException e) {
                    ops.add(new Op(at, false, OP_TIMEOUT.toMillis(), "délai de " + OP_TIMEOUT.toSeconds() + " s dépassé"));
                    f.cancel(true);
                } catch (Exception e) {
                    Throwable c = e.getCause() == null ? e : e.getCause();
                    String m = c.getClass().getSimpleName() + ": " + String.valueOf(c.getMessage());
                    ops.add(new Op(at, false, (System.nanoTime() - start) / 1_000_000, m.substring(0, Math.min(160, m.length()))));
                }
                try {
                    Thread.sleep(200);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
            pool.shutdownNow();
        }
    }

    private static long count(S3Client s3, String prefix) {
        return s3.listObjectsV2Paginator(r -> r.bucket("lake").prefix(prefix)).contents().stream().count();
    }

    /** Connexions de Polaris vers S3 (port 9000) en CLOSE_WAIT (état 08 de /proc/net/tcp*). */
    private static int closeWait(GenericContainer<?> polaris) throws Exception {
        String tcp = polaris.execInContainer("sh", "-c", "cat /proc/net/tcp /proc/net/tcp6 2>/dev/null").getStdout();
        int n = 0;
        for (String line : tcp.split("\n")) {
            String[] f = line.trim().split("\\s+");
            if (f.length > 3 && f[2].endsWith(":2328") && "08".equals(f[3])) {
                n++;
            }
        }
        return n;
    }

    /** L'API de Polaris sous {@code root} (authentification interne du banc). */
    private static final class Admin {
        private final String base;
        private final HttpClient http = HttpClient.newHttpClient();
        private final String token;

        Admin(String base) throws Exception {
            this.base = base;
            String form = "grant_type=client_credentials&client_id=root&client_secret=" + URLEncoder.encode(ROOT_SECRET, StandardCharsets.UTF_8)
                    + "&scope=PRINCIPAL_ROLE:ALL";
            HttpResponse<String> r = this.http.send(HttpRequest.newBuilder(URI.create(base + "/api/catalog/v1/oauth/tokens"))
                    .header("Content-Type", "application/x-www-form-urlencoded").POST(HttpRequest.BodyPublishers.ofString(form)).build(),
                    HttpResponse.BodyHandlers.ofString());
            this.token = JSON.readTree(r.body()).path("access_token").asString("");
            assertThat(this.token).as("jeton root : " + r.body()).isNotBlank();
        }

        private HttpResponse<String> call(String method, String path, String body) throws Exception {
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(this.base + path)).header("Authorization", "Bearer " + this.token)
                    .header("Content-Type", "application/json").timeout(Duration.ofSeconds(60));
            b.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
            return this.http.send(b.build(), HttpResponse.BodyHandlers.ofString());
        }

        void createCatalog(String endpoint, String endpointInternal, String dropWithPurge) throws Exception {
            String body = """
                    {"catalog": {"type": "INTERNAL", "name": "graal",
                      "properties": {"default-base-location": "s3://lake/", "polaris.config.drop-with-purge.enabled": "%s"},
                      "storageConfigInfo": {"storageType": "S3", "allowedLocations": ["s3://lake/"], "endpoint": "%s",
                        "endpointInternal": "%s", "pathStyleAccess": true, "stsUnavailable": true, "region": "us-east-1"}}}"""
                    .formatted(dropWithPurge, endpoint, endpointInternal);
            HttpResponse<String> r = call("POST", "/api/management/v1/catalogs", body);
            assertThat(r.statusCode()).as(r.body()).isEqualTo(201);
            // Comme les rôles de locataire de graal (TABLE_DROP + écriture), en un droit pour le banc.
            r = call("PUT", "/api/management/v1/catalogs/graal/catalog-roles/catalog_admin/grants",
                    "{\"grant\": {\"type\": \"catalog\", \"privilege\": \"CATALOG_MANAGE_CONTENT\"}}");
            assertThat(r.statusCode()).as(r.body()).isBetween(200, 204);
        }

        JsonNode load(TableIdentifier id) throws Exception {
            HttpResponse<String> r = call("GET", "/api/catalog/v1/graal/namespaces/" + id.namespace() + "/tables/" + id.name(), null);
            assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
            return JSON.readTree(r.body());
        }

        int drop(TableIdentifier id, String query) throws Exception {
            return call("DELETE", "/api/catalog/v1/graal/namespaces/" + id.namespace() + "/tables/" + id.name() + "?" + query, null).statusCode();
        }
    }

    /** La file, en mémoire (la vraie est en base : {@link IcebergPurgeWorkerOnPostgresTest}). */
    private static final class InMemoryStore implements IcebergPurgeStore {
        private final ConcurrentLinkedQueue<Purge> pending = new ConcurrentLinkedQueue<>();

        @Override
        public reactor.core.publisher.Mono<String> enqueue(String tenantId, String table, String metadataLocation, String location,
                                                           String requestedBy, Instant now) {
            String id = UUID.randomUUID().toString();
            this.pending.add(new Purge(id, tenantId, table, metadataLocation, location, requestedBy, now, 1));
            return reactor.core.publisher.Mono.just(id);
        }

        @Override
        public reactor.core.publisher.Mono<Purge> claim(Instant now, Duration lease) {
            return reactor.core.publisher.Mono.justOrEmpty(this.pending.poll());
        }

        @Override
        public reactor.core.publisher.Mono<Void> renew(String id, Instant now, Duration lease, long deletedObjects) {
            return reactor.core.publisher.Mono.empty();
        }

        @Override
        public reactor.core.publisher.Mono<Void> complete(String id, Instant now, long deletedObjects, long skippedObjects) {
            return reactor.core.publisher.Mono.empty();
        }

        @Override
        public reactor.core.publisher.Mono<Void> fail(String id, Instant now, Instant nextAttemptAt, String error, boolean terminal) {
            return reactor.core.publisher.Mono.error(new AssertionError("purge en échec : " + error));
        }
    }
}
