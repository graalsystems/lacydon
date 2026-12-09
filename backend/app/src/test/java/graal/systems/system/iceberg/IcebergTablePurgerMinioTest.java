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
import software.amazon.awssdk.services.s3.model.S3Exception;

import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link IcebergTablePurger} contre un VRAI stockage S3 (MinIO) et une VRAIE table Iceberg (métadonnées, listes de
 * manifestes et manifestes écrits par Iceberg 1.11) : tout ce que la table référence sous son emplacement est effacé,
 * rien d'autre — ni la table voisine au préfixe ressemblant, ni un fichier d'un autre locataire qu'un manifeste
 * forgé désignerait. Avec le STS, le stockage le refuse aussi (politique de session). ADR 0117, #446.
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
        // Le compte « de Polaris » : tout le bucket, comme le rôle STS du RGW ; la session le borne.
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

    /** Des opérations de table minimales sur S3 : Iceberg écrit lui-même métadonnées, listes et manifestes. */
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

    /** Une table à {@code s3://lake/<prefix>} : {@code files} objets de données en deux ajouts, plus {@code extra} référencés. */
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
    @DisplayName("tout ce que la table référence sous son emplacement est effacé, rien d'autre ; la reprise est sans effet")
    void purgesTheTableAndNothingElse() {
        String tenant = "acme";
        root.putObject(r -> r.bucket(BUCKET).key("t_other/secret.parquet"), RequestBody.fromString("à B"));
        root.putObject(r -> r.bucket(BUCKET).key("t_acme/autre/x.parquet"), RequestBody.fromString("autre table de A"));
        S3TableOps neighbour = table("t_acme/sales_2", 4, List.of());
        S3TableOps sales = table("t_acme/sales", 40,
                List.of("s3://lake/t_other/secret.parquet", "s3://lake/t_acme/autre/x.parquet", "s3://lake/t_acme/sales/../../t_other/secret.parquet"));
        int before = keys("t_acme/sales/").size();
        assertThat(before).as("40 données + 2 manifestes + 2 listes + 3 métadonnées").isEqualTo(47);
        List<String> neighbourKeys = keys("t_acme/sales_2/");

        IcebergPurgeSettings settings = new IcebergPurgeSettings(true, Duration.ofSeconds(5), 10, 100_000, Duration.ofMinutes(10), 5,
                IcebergPurgeSettings.Policy.ALLOWED);
        AtomicLong progress = new AtomicLong();
        List<Long> waits = new ArrayList<>();
        IcebergTablePurger purger = new IcebergTablePurger(settings, BUCKET, "", IcebergTablePurger.stsScoped(storage("")))
                .withSleeper(waits::add);
        IcebergTablePurger.Result r = purger.purge(tenant, sales.metadataLocation(), "s3://lake/t_acme/sales", progress::set);

        assertThat(keys("t_acme/sales/")).isEmpty();
        assertThat(r.deleted()).isEqualTo(47);
        assertThat(r.skipped()).as("deux fichiers hors de la table, une clé à ..").isEqualTo(3);
        assertThat(progress.get()).isEqualTo(47);
        assertThat(keys("t_other/")).containsExactly("t_other/secret.parquet");
        assertThat(keys("t_acme/autre/")).containsExactly("t_acme/autre/x.parquet");
        assertThat(keys("t_acme/sales_2/")).containsExactlyElementsOf(neighbourKeys);

        // Reprise après coup : le fichier de métadonnées (effacé en dernier) n'est plus là, rien à faire.
        assertThat(purger.purge(tenant, sales.metadataLocation(), "s3://lake/t_acme/sales", null)).isEqualTo(new IcebergTablePurger.Result(0, 0));
        assertThat(neighbour.metadataLocation()).isNotNull();
    }

    @Test
    @DisplayName("STS : la session ne lit que sous le locataire et ne supprime que sous la table (le stockage refuse le reste)")
    void theSessionIsBoundedByTheStorage() {
        root.putObject(r -> r.bucket(BUCKET).key("t_beta/voisin/y.parquet"), RequestBody.fromString("y"));
        root.putObject(r -> r.bucket(BUCKET).key("t_gamma/z.parquet"), RequestBody.fromString("z"));
        S3TableOps t = table("t_beta/orders", 6, List.of());
        try (IcebergTablePurger.Session session = IcebergTablePurger.stsScoped(storage("arn:aws:iam:::role/graal-iceberg-tenant"))
                .open(BUCKET, "t_beta/", "t_beta/orders/")) {
            S3Client s3 = session.s3();
            assertThat(s3.getObjectAsBytes(r -> r.bucket(BUCKET).key("t_beta/voisin/y.parquet")).asUtf8String()).isEqualTo("y");
            assertThat(status(() -> s3.getObjectAsBytes(r -> r.bucket(BUCKET).key("t_gamma/z.parquet")))).isEqualTo(403);
            assertThat(status(() -> s3.deleteObject(r -> r.bucket(BUCKET).key("t_beta/voisin/y.parquet")))).isEqualTo(403);
            assertThat(status(() -> s3.putObject(r -> r.bucket(BUCKET).key("t_beta/orders/new"), RequestBody.fromString("n")))).isEqualTo(403);
        }
        IcebergPurgeSettings settings = new IcebergPurgeSettings(true, Duration.ofSeconds(5), 500, 100_000, Duration.ofMinutes(10), 5,
                IcebergPurgeSettings.Policy.ALLOWED);
        IcebergTablePurger.Result r = new IcebergTablePurger(settings, BUCKET, "",
                IcebergTablePurger.stsScoped(storage("arn:aws:iam:::role/graal-iceberg-tenant")))
                .purge("beta", t.metadataLocation(), "s3://lake/t_beta/orders", null);
        assertThat(keys("t_beta/orders/")).isEmpty();
        assertThat(r.deleted()).isEqualTo(6 + 2 + 2 + 3);
        assertThat(keys("t_beta/voisin/")).containsExactly("t_beta/voisin/y.parquet");
    }

    @Test
    @DisplayName("refus terminal : table hors du locataire, autre bucket, racine du locataire")
    void refusesOutsideTheTenant() {
        IcebergTablePurger purger = new IcebergTablePurger(IcebergPurgeSettings.defaults(), BUCKET, "", (b, r, d) -> {
            throw new AssertionError("aucun accès S3 ne doit être ouvert");
        });
        assertThatThrownBy(() -> purger.purge("acme", "s3://lake/t_other/x/metadata/v1.metadata.json", "s3://lake/t_other/x", null))
                .isInstanceOf(IcebergTablePurger.Refused.class);
        assertThatThrownBy(() -> purger.purge("acme", "s3://ailleurs/t_acme/x/metadata/v1.metadata.json", "s3://ailleurs/t_acme/x", null))
                .isInstanceOf(IcebergTablePurger.Refused.class);
        assertThatThrownBy(() -> purger.purge("acme", "s3://lake/t_acme/metadata/v1.metadata.json", "s3://lake/t_acme/", null))
                .isInstanceOf(IcebergTablePurger.Refused.class);
        assertThatThrownBy(() -> purger.purge("acme", "s3://lake/t_other/x/v1.metadata.json", "s3://lake/t_acme/x", null))
                .isInstanceOf(IcebergTablePurger.Refused.class);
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
