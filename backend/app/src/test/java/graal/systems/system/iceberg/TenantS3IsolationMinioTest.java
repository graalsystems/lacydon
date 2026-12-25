package graal.systems.system.iceberg;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.app.testing.CountingMinio;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.AwsCredentials;
import software.amazon.awssdk.auth.credentials.AwsSessionCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.model.ObjectCannedACL;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.model.S3Object;
import software.amazon.awssdk.services.sts.StsClient;
import software.amazon.awssdk.services.sts.model.Credentials;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The two protections of {@link TenantS3Isolation} on a REAL MinIO, which does not know the conditions of the bucket policy
 * and refuses it whole. The facade, which signs nothing before the policy is set, stays closed. In {@code rest} mode the
 * credentials that Polaris hands over are bounded by a session policy: these are what must hold without the other.
 */
@Testcontainers(disabledWithoutDocker = true)
class TenantS3IsolationMinioTest {

    private static final String BUCKET = "graal-iceberg";
    private static final String ROLE = "arn:aws:iam:::role/graal-iceberg-tenant";
    private static GenericContainer<?> minio;
    private static String endpoint;
    private static S3Client warehouse;

    @BeforeAll
    @SuppressWarnings("resource")
    static void start() {
        minio = new GenericContainer<>(DockerImageName.parse(CountingMinio.IMAGE))
                .withEnv(Map.of("MINIO_ROOT_USER", CountingMinio.ACCESS_KEY, "MINIO_ROOT_PASSWORD", CountingMinio.SECRET_KEY))
                .withCommand("server", "/data")
                .withExposedPorts(9000)
                .waitingFor(Wait.forHttp("/minio/health/live").forPort(9000).withStartupTimeout(Duration.ofMinutes(2)));
        minio.start();
        endpoint = "http://" + ("localhost".equals(minio.getHost()) ? "127.0.0.1" : minio.getHost()) + ":" + minio.getMappedPort(9000);
        warehouse = s3(AwsBasicCredentials.create(CountingMinio.ACCESS_KEY, CountingMinio.SECRET_KEY));
        warehouse.createBucket(b -> b.bucket(BUCKET));
        warehouse.putObject(b -> b.bucket(BUCKET).key("t_other/secret.txt"), RequestBody.fromString("TENANT B DATA"));
    }

    @AfterAll
    static void stop() {
        if (minio != null) {
            minio.stop();
        }
    }

    @Test
    @DisplayName("MinIO refuses the bucket policy: the facade hands over no credentials without it")
    void theFacadeStaysClosed() {
        TenantS3Isolation isolation = new TenantS3Isolation(new IcebergSettings("jdbc:postgresql://pg/iceberg", "u", "p", "graal",
                "s3://" + BUCKET + "/", endpoint, endpoint, "us-east-1", CountingMinio.ACCESS_KEY, CountingMinio.SECRET_KEY, ""), ROLE, BUCKET);
        assertThatThrownBy(() -> isolation.credentials("t_mine/")).hasMessageContaining("x-amz-")
                .isInstanceOfSatisfying(S3Exception.class, e -> assertThat(e.statusCode()).isEqualTo(400));
    }

    @Test
    @DisplayName("the session policy alone: nothing of another tenant is read, listed or copied, nothing is made public")
    void theSessionPolicyAlone() throws Exception {
        S3Client mine = session("t_mine/");
        mine.putObject(b -> b.bucket(BUCKET).key("t_mine/a.txt"), RequestBody.fromString("mine"));
        mine.copyObject(b -> b.sourceBucket(BUCKET).sourceKey("t_mine/a.txt").destinationBucket(BUCKET).destinationKey("t_mine/b.txt"));

        refused(() -> mine.getObjectAsBytes(b -> b.bucket(BUCKET).key("t_other/secret.txt")));
        refused(() -> mine.listObjectsV2(b -> b.bucket(BUCKET).prefix("t_other/")));
        refused(() -> mine.copyObject(b -> b.sourceBucket(BUCKET).sourceKey("t_other/secret.txt")
                .destinationBucket(BUCKET).destinationKey("t_mine/stolen.txt")));
        String upload = mine.createMultipartUpload(b -> b.bucket(BUCKET).key("t_mine/parts.bin")).uploadId();
        refused(() -> mine.uploadPartCopy(b -> b.sourceBucket(BUCKET).sourceKey("t_other/secret.txt")
                .destinationBucket(BUCKET).destinationKey("t_mine/parts.bin").uploadId(upload).partNumber(1)));
        refused(() -> mine.putObject(b -> b.bucket(BUCKET).key("t_other/x.txt"), RequestBody.fromString("x")));

        // MinIO has no ACL: it takes the header, and the object is no more public than the others.
        mine.putObject(b -> b.bucket(BUCKET).key("t_mine/public.txt").acl(ObjectCannedACL.PUBLIC_READ), RequestBody.fromString("x"));
        try (HttpClient anybody = HttpClient.newHttpClient()) {
            assertThat(anybody.send(HttpRequest.newBuilder(URI.create(endpoint + "/" + BUCKET + "/t_mine/public.txt")).build(),
                    HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(403);
        }
        assertThat(warehouse.listObjectsV2(b -> b.bucket(BUCKET)).contents()).extracting(S3Object::key)
                .containsExactlyInAnyOrder("t_mine/a.txt", "t_mine/b.txt", "t_mine/public.txt", "t_other/secret.txt");
    }

    private static void refused(ThrowingCallable request) {
        assertThatThrownBy(request).isInstanceOfSatisfying(S3Exception.class, e -> assertThat(e.statusCode()).isEqualTo(403));
    }

    /** Credentials bounded as those of a tenant are. */
    private static S3Client session(String keyPrefix) {
        try (StsClient sts = StsClient.builder().endpointOverride(URI.create(endpoint)).region(Region.US_EAST_1)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(CountingMinio.ACCESS_KEY, CountingMinio.SECRET_KEY)))
                .httpClient(UrlConnectionHttpClient.create()).build()) {
            Credentials c = sts.assumeRole(b -> b.roleArn(ROLE).roleSessionName("graal-test").durationSeconds(900)
                    .policy(TenantS3Isolation.sessionPolicy(BUCKET, keyPrefix))).credentials();
            return s3(AwsSessionCredentials.create(c.accessKeyId(), c.secretAccessKey(), c.sessionToken()));
        }
    }

    private static S3Client s3(AwsCredentials credentials) {
        return S3Client.builder().endpointOverride(URI.create(endpoint)).region(Region.US_EAST_1)
                .credentialsProvider(StaticCredentialsProvider.create(credentials))
                .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build())
                .httpClient(UrlConnectionHttpClient.create()).build();
    }
}
