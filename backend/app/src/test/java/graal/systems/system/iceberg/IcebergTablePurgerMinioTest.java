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
import io.minio.admin.MinioAdminClient;
import io.minio.admin.UserInfo;
import org.apache.iceberg.BaseMetastoreTableOperations;
import org.apache.iceberg.BaseTable;
import org.apache.iceberg.DataFiles;
import org.apache.iceberg.FileFormat;
import org.apache.iceberg.PartitionSpec;
import org.apache.iceberg.Schema;
import org.apache.iceberg.Table;
import org.apache.iceberg.TableMetadata;
import org.apache.iceberg.aws.s3.S3FileIO;
import org.apache.iceberg.io.FileIO;
import org.apache.iceberg.types.Types;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mockito;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.model.DeleteObjectsRequest;
import software.amazon.awssdk.services.s3.model.DeleteObjectsResponse;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Response;
import software.amazon.awssdk.services.s3.model.S3Object;
import software.amazon.awssdk.services.s3.model.S3Exception;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link IcebergTablePurger} against a REAL S3 storage (MinIO) and a REAL Iceberg table (metadata, manifest
 * lists and manifests written by Iceberg 1.11): everything the table references under its location is erased,
 * nothing else — neither the neighboring table with a look-alike prefix, nor another tenant's file that a forged
 * manifest would point to. With STS, the storage refuses it too (session policy). ADR 0117, #446.
 */
@org.testcontainers.junit.jupiter.Testcontainers(disabledWithoutDocker = true)
class IcebergTablePurgerMinioTest {

    private static final String BUCKET = "lake";
    private static final String STS_USER = "polaris-account";
    private static final String STS_SECRET = "polaris-account-secret";
    private static GenericContainer<?> minio;
    private static String endpoint;
    private static S3Client root;

    @BeforeAll
    @SuppressWarnings("resource")
    static void start() throws Exception {
        minio = new GenericContainer<>(DockerImageName.parse(CountingMinio.IMAGE))
                .withEnv(Map.of("MINIO_ROOT_USER", CountingMinio.ACCESS_KEY, "MINIO_ROOT_PASSWORD", CountingMinio.SECRET_KEY))
                .withCommand("server", "/data")
                .withExposedPorts(9000)
                .waitingFor(Wait.forHttp("/minio/health/live").forPort(9000).withStartupTimeout(Duration.ofMinutes(2)));
        minio.start();
        String host = "localhost".equals(minio.getHost()) ? "127.0.0.1" : minio.getHost();
        endpoint = "http://" + host + ":" + minio.getMappedPort(9000);
        root = s3(CountingMinio.ACCESS_KEY, CountingMinio.SECRET_KEY);
        root.createBucket(r -> r.bucket(BUCKET));
        // The "Polaris" account: the whole bucket, like the RGW's STS role; the session bounds it.
        MinioAdminClient admin = MinioAdminClient.builder().endpoint(endpoint)
                .credentials(CountingMinio.ACCESS_KEY, CountingMinio.SECRET_KEY).build();
        admin.addCannedPolicy("lake-all", """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":["s3:*"],
                 "Resource":["arn:aws:s3:::lake","arn:aws:s3:::lake/*"]}]}""");
        admin.addUser(STS_USER, UserInfo.Status.ENABLED, STS_SECRET, "lake-all", null);
        admin.setPolicy(STS_USER, false, "lake-all");
    }

    @AfterAll
    static void stop() {
        if (minio != null) {
            minio.stop();
        }
    }

    private static S3Client s3(String ak, String sk) {
        return S3Client.builder().endpointOverride(URI.create(endpoint)).region(Region.US_EAST_1)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(ak, sk)))
                .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build())
                .httpClient(UrlConnectionHttpClient.create()).build();
    }

    /** Minimal table operations on S3: Iceberg itself writes metadata, lists and manifests. */
    static final class S3TableOps extends BaseMetastoreTableOperations {
        private final FileIO io;
        private final String name;
        private volatile String current;

        S3TableOps(FileIO io, String name) {
            this.io = io;
            this.name = name;
        }

        @Override
        protected void doRefresh() {
            refreshFromMetadataLocation(this.current);
        }

        @Override
        protected void doCommit(TableMetadata base, TableMetadata metadata) {
            this.current = writeNewMetadataIfRequired(base == null, metadata);
        }

        @Override
        public FileIO io() {
            return this.io;
        }

        @Override
        protected String tableName() {
            return this.name;
        }

        String metadataLocation() {
            return this.current;
        }
    }

    private static final Schema SCHEMA = new Schema(Types.NestedField.optional(1, "k", Types.LongType.get()));

    /**
     * A table at {@code s3://lake/<prefix>}: {@code files} data objects in two appends, plus {@code extra}
     * referenced.
     */
    private static S3TableOps table(String prefix, int files, List<String> extra) {
        S3FileIO io = new S3FileIO(() -> root);
        S3TableOps ops = new S3TableOps(io, prefix);
        ops.commit(null, TableMetadata.newTableMetadata(SCHEMA, PartitionSpec.unpartitioned(), "s3://" + BUCKET + "/" + prefix,
                Map.of("write.metadata.previous-versions-max", "10")));
        Table t = new BaseTable(ops, prefix);
        for (int batch = 0; batch < 2; batch++) {
            var append = t.newFastAppend();
            for (int i = 0; i < files / 2; i++) {
                String key = prefix + "/data/" + batch + "-" + i + "-" + UUID.randomUUID() + ".parquet";
                root.putObject(r -> r.bucket(BUCKET).key(key), RequestBody.fromString("x"));
                append.appendFile(dataFile("s3://" + BUCKET + "/" + key));
            }
            if (batch == 1) {
                extra.forEach(location -> append.appendFile(dataFile(location)));
            }
            append.commit();
        }
        return ops;
    }

    private static org.apache.iceberg.DataFile dataFile(String location) {
        return DataFiles.builder(PartitionSpec.unpartitioned()).withPath(location).withFileSizeInBytes(1).withRecordCount(1)
                .withFormat(FileFormat.PARQUET).build();
    }

    private static List<String> keys(String prefix) {
        List<String> out = new ArrayList<>();
        root.listObjectsV2Paginator(r -> r.bucket(BUCKET).prefix(prefix)).contents().forEach(o -> out.add(o.key()));
        return out;
    }

    private static PolarisSettings.Storage storage(String roleArn) {
        return new PolarisSettings.Storage(BUCKET, "", endpoint, endpoint, "us-east-1", roleArn, endpoint, STS_USER, STS_SECRET);
    }

    @Test
    @DisplayName("everything the table references under its location is erased, nothing else; resuming has no effect")
    void purgesTheTableAndNothingElse() {
        String tenant = "acme";
        root.putObject(r -> r.bucket(BUCKET).key("t_other/secret.parquet"), RequestBody.fromString("belongs to B"));
        root.putObject(r -> r.bucket(BUCKET).key("t_acme/other/x.parquet"), RequestBody.fromString("another table of A"));
        S3TableOps neighbour = table("t_acme/sales_2", 4, List.of());
        S3TableOps sales = table("t_acme/sales", 40,
                List.of("s3://lake/t_other/secret.parquet", "s3://lake/t_acme/other/x.parquet", "s3://lake/t_acme/sales/../../t_other/secret.parquet"));
        int before = keys("t_acme/sales/").size();
        assertThat(before).as("40 data + 2 manifests + 2 lists + 3 metadata").isEqualTo(47);
        List<String> neighbourKeys = keys("t_acme/sales_2/");

        IcebergPurgeSettings settings = new IcebergPurgeSettings(true, Duration.ofSeconds(5), 10, 100_000, Duration.ofMinutes(10), 5,
                IcebergPurgeSettings.Policy.ALLOWED);
        AtomicLong progress = new AtomicLong();
        List<Long> waits = new ArrayList<>();
        IcebergTablePurger purgeTables = new IcebergTablePurger(settings, BUCKET, "", IcebergTablePurger.stsScoped(storage("")))
                .withSleeper(waits::add);
        IcebergTablePurger.Result r = purgeTables.purge(tenant, sales.metadataLocation(), "s3://lake/t_acme/sales", progress::set);

        assertThat(keys("t_acme/sales/")).isEmpty();
        assertThat(r.deleted()).isEqualTo(47);
        assertThat(r.skipped()).as("two files outside the table, one key with ..").isEqualTo(3);
        assertThat(progress.get()).isEqualTo(47);
        assertThat(keys("t_other/")).containsExactly("t_other/secret.parquet");
        assertThat(keys("t_acme/other/")).containsExactly("t_acme/other/x.parquet");
        assertThat(keys("t_acme/sales_2/")).containsExactlyElementsOf(neighbourKeys);

        // Picked up after the fact: the metadata file (erased last) is no longer there, nothing to do.
        assertThat(purgeTables.purge(tenant, sales.metadataLocation(), "s3://lake/t_acme/sales", null)).isEqualTo(new IcebergTablePurger.Result(0, 0));
        assertThat(neighbour.metadataLocation()).isNotNull();
    }

    @Test
    @DisplayName("STS: the session only reads under the tenant and only deletes under the table (the storage refuses the rest)")
    void theSessionIsBoundedByTheStorage() {
        root.putObject(r -> r.bucket(BUCKET).key("t_beta/neighbour/y.parquet"), RequestBody.fromString("y"));
        root.putObject(r -> r.bucket(BUCKET).key("t_gamma/z.parquet"), RequestBody.fromString("z"));
        S3TableOps t = table("t_beta/orders", 6, List.of());
        try (IcebergTablePurger.Session session = IcebergTablePurger.stsScoped(storage("arn:aws:iam:::role/graal-iceberg-tenant"))
                .open(BUCKET, "t_beta/", "t_beta/orders/")) {
            S3Client s3 = session.s3();
            assertThat(s3.getObjectAsBytes(r -> r.bucket(BUCKET).key("t_beta/neighbour/y.parquet")).asUtf8String()).isEqualTo("y");
            assertThat(status(() -> s3.getObjectAsBytes(r -> r.bucket(BUCKET).key("t_gamma/z.parquet")))).isEqualTo(403);
            assertThat(status(() -> s3.deleteObject(r -> r.bucket(BUCKET).key("t_beta/neighbour/y.parquet")))).isEqualTo(403);
            assertThat(status(() -> s3.putObject(r -> r.bucket(BUCKET).key("t_beta/orders/new"), RequestBody.fromString("n")))).isEqualTo(403);
        }
        IcebergPurgeSettings settings = new IcebergPurgeSettings(true, Duration.ofSeconds(5), 500, 100_000, Duration.ofMinutes(10), 5,
                IcebergPurgeSettings.Policy.ALLOWED);
        IcebergTablePurger.Result r = new IcebergTablePurger(settings, BUCKET, "",
                IcebergTablePurger.stsScoped(storage("arn:aws:iam:::role/graal-iceberg-tenant")))
                .purge("beta", t.metadataLocation(), "s3://lake/t_beta/orders", null);
        assertThat(keys("t_beta/orders/")).isEmpty();
        assertThat(r.deleted()).isEqualTo(6 + 2 + 2 + 3);
        assertThat(keys("t_beta/neighbour/")).containsExactly("t_beta/neighbour/y.parquet");
    }

    @Test
    @DisplayName("terminal refusal: table outside the tenant, other bucket, tenant root")
    void refusesOutsideTheTenant() {
        IcebergTablePurger purgeTables = new IcebergTablePurger(IcebergPurgeSettings.defaults(), BUCKET, "", (b, r, d) -> {
            throw new AssertionError("no S3 access must be opened");
        });
        assertThatThrownBy(() -> purgeTables.purge("acme", "s3://lake/t_other/x/metadata/v1.metadata.json", "s3://lake/t_other/x", null))
                .isInstanceOf(IcebergTablePurger.Refused.class);
        assertThatThrownBy(() -> purgeTables.purge("acme", "s3://elsewhere/t_acme/x/metadata/v1.metadata.json", "s3://elsewhere/t_acme/x", null))
                .isInstanceOf(IcebergTablePurger.Refused.class);
        assertThatThrownBy(() -> purgeTables.purge("acme", "s3://lake/t_acme/metadata/v1.metadata.json", "s3://lake/t_acme/", null))
                .isInstanceOf(IcebergTablePurger.Refused.class);
        assertThatThrownBy(() -> purgeTables.purge("acme", "s3://lake/t_other/x/v1.metadata.json", "s3://lake/t_acme/x", null))
                .isInstanceOf(IcebergTablePurger.Refused.class);
    }

    // ── Every file of a deleted tenant ─────────────────────────────────────────────────────────

    private static void put(String key) {
        root.putObject(r -> r.bucket(BUCKET).key(key), RequestBody.fromString("x"));
    }

    private static IcebergTablePurger purger(String rootPrefix, String roleArn) {
        IcebergPurgeSettings settings = new IcebergPurgeSettings(true, Duration.ofSeconds(5), 10, 100_000, Duration.ofMinutes(10), 5,
                IcebergPurgeSettings.Policy.ALLOWED);
        return new IcebergTablePurger(settings, BUCKET, rootPrefix, IcebergTablePurger.stsScoped(storage(roleArn)));
    }

    /** The storage dates an object by its own clock: a pause on each side keeps the cutoff unambiguous. */
    private static Instant cutoff() {
        try {
            Thread.sleep(1_100);
            Instant now = Instant.now();
            Thread.sleep(1_100);
            return now;
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    @ParameterizedTest(name = "STS role: \"{0}\"")
    @ValueSource(strings = {"", "arn:aws:iam:::role/graal-iceberg-tenant"})
    @DisplayName("a deleted tenant: tables and orphans erased page after page; newer files and the longer neighbour kept")
    void purgesEveryFileOfTheTenant(String role) {
        String root = role.isEmpty() ? "wh-plain/" : "wh-sts/";
        String own = root + "t_gone/";
        table(own + "sales", 4, List.of());
        put(own + "orphan.parquet");
        put(own + "raw/deep/orphan.parquet");
        for (int i = 0; i < 1_050; i++) {
            put(own + "many/" + i);
        }
        List<String> kept = List.of(root + "t_gonex/a.parquet", root + "t_gone_bis/a.parquet", root + "t_gone.bak", root + "t_gone");
        kept.stream().filter(k -> !k.equals(root + "t_gone")).forEach(IcebergTablePurgerMinioTest::put);
        int before = keys(own).size();
        Instant requested = cutoff();
        put(own + "written-after.parquet");

        AtomicLong progress = new AtomicLong();
        IcebergTablePurger.Result r = purger(root, role).purgeTenant("gone", "s3://lake/" + own, requested, progress::set);

        assertThat(keys(own)).containsExactly(own + "written-after.parquet");
        assertThat(r.deleted()).isEqualTo(before);
        assertThat(r.skipped()).isEqualTo(1);
        assertThat(progress.get()).isEqualTo(before);
        assertThat(keys(root + "t_gone")).containsAll(kept.subList(0, 3));
        assertThat(purger(root, role).purgeTenant("gone", "s3://lake/" + own, requested, null).deleted()).isZero();
    }

    @Test
    @DisplayName("is there any file of the tenant? the longer neighbour's are not its own")
    void hasFiles() {
        put("t_solox/a.parquet");
        IcebergTablePurger purger = purger("", "arn:aws:iam:::role/graal-iceberg-tenant");
        assertThat(purger.hasFiles("solo")).isFalse();
        put("t_solo/a.parquet");
        assertThat(purger.hasFiles("solo")).isTrue();
    }

    @Test
    @DisplayName("STS: the session of a tenant's purge lists and deletes under its prefix, and nowhere else")
    void theTenantSessionIsBoundedByTheStorage() {
        put("t_delta/a.parquet");
        put("t_deltax/a.parquet");
        try (IcebergTablePurger.Session session = IcebergTablePurger.stsScoped(storage("arn:aws:iam:::role/graal-iceberg-tenant"))
                .openTenant(BUCKET, "t_delta/")) {
            S3Client s3 = session.s3();
            assertThat(s3.listObjectsV2(r -> r.bucket(BUCKET).prefix("t_delta/")).contents()).hasSize(1);
            assertThat(status(() -> s3.listObjectsV2(r -> r.bucket(BUCKET).prefix("t_delta")))).isEqualTo(403);
            assertThat(status(() -> s3.listObjectsV2(r -> r.bucket(BUCKET)))).isEqualTo(403);
            assertThat(status(() -> s3.deleteObject(r -> r.bucket(BUCKET).key("t_deltax/a.parquet")))).isEqualTo(403);
        }
        // The session of a TABLE purge still lists nothing.
        assertThat(IcebergTablePurger.sessionPolicy(BUCKET, "t_delta/", "t_delta/orders/")).doesNotContain("ListBucket");
    }

    @Test
    @DisplayName("a key with a . or .. segment is left and counted")
    void dotSegmentsAreLeft() {
        S3Client s3 = Mockito.mock(S3Client.class);
        Instant old = Instant.now().minusSeconds(60);
        Mockito.when(s3.listObjectsV2(Mockito.any(ListObjectsV2Request.class))).thenReturn(ListObjectsV2Response.builder()
                .contents(S3Object.builder().key("t_acme/../t_b/x").lastModified(old).build(),
                        S3Object.builder().key("t_acme//x").lastModified(old).build(),
                        S3Object.builder().key("t_b/x").lastModified(old).build(),
                        S3Object.builder().key("t_acme/x ").lastModified(old).build())
                .isTruncated(false).build());
        List<String> asked = new ArrayList<>();
        Mockito.when(s3.deleteObjects(Mockito.<Consumer<DeleteObjectsRequest.Builder>>any())).thenAnswer(call -> {
            DeleteObjectsRequest.Builder b = DeleteObjectsRequest.builder();
            call.<Consumer<DeleteObjectsRequest.Builder>>getArgument(0).accept(b);
            b.build().delete().objects().forEach(o -> asked.add(o.key()));
            return DeleteObjectsResponse.builder().build();
        });
        IcebergTablePurger.Result r = new IcebergTablePurger(IcebergPurgeSettings.defaults(), BUCKET, "",
                (b, read, delete) -> new IcebergTablePurger.Session(s3, null))
                .purgeTenant("acme", "s3://lake/t_acme/", Instant.now(), null);

        assertThat(asked).as("the key as the storage gave it, trailing space included").containsExactly("t_acme/x ");
        assertThat(r).isEqualTo(new IcebergTablePurger.Result(1, 3));
    }

    @Test
    @DisplayName("terminal refusal: a location that is not exactly the tenant's prefix, never the bucket")
    void refusesAnotherPrefix() {
        IcebergTablePurger purger = new IcebergTablePurger(IcebergPurgeSettings.defaults(), BUCKET, "", (b, r, d) -> {
            throw new AssertionError("no S3 access must be opened");
        });
        for (String location : List.of("s3://lake/", "s3://lake/t_acme", "s3://lake/t_acmex/", "s3://lake/t_other/",
                "s3://lake/t_acme/sales/", "s3://elsewhere/t_acme/", "s3://lake/wh/t_acme/", "")) {
            assertThatThrownBy(() -> purger.purgeTenant("acme", location, Instant.now(), null)).as(location)
                    .isInstanceOf(IcebergTablePurger.Refused.class);
        }
        for (String id : List.of("", " ")) {
            assertThatThrownBy(() -> purger.purgeTenant(id, "s3://lake/t_/", Instant.now(), null))
                    .isInstanceOf(IcebergTablePurger.Refused.class);
        }
    }

    private static int status(Runnable r) {
        try {
            r.run();
            return 200;
        } catch (S3Exception e) {
            return e.statusCode();
        }
    }
}
