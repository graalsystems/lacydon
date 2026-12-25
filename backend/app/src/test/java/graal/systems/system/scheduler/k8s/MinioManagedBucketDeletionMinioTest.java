package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import graal.systems.app.testing.CountingMinio;
import graal.systems.core.Secret;
import graal.systems.core.Tenant;
import graal.systems.system.Bucket;
import graal.systems.system.Infrastructure;
import graal.systems.system.ManagedBucketStorage;
import graal.systems.system.ManagedS3Uri;
import graal.systems.system.adapter.InfrastructureRepositoryAdapter;
import io.minio.BucketExistsArgs;
import io.minio.MinioClient;
import io.minio.PutObjectArgs;
import io.minio.RemoveBucketArgs;
import io.minio.admin.MinioAdminClient;
import io.minio.admin.UserInfo;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.slf4j.LoggerFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;
import reactor.core.publisher.Mono;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Deleting a managed bucket on a REAL MinIO also removes the storage account and the policy created with it, and no
 * account of anybody else.
 */
@org.testcontainers.junit.jupiter.Testcontainers(disabledWithoutDocker = true)
class MinioManagedBucketDeletionMinioTest {

    private static GenericContainer<?> minio;
    private static MinioClient client;
    private static MinioAdminClient admin;
    private static String endpoint;

    private final Tenant tenant = new Tenant();
    private final InfrastructureRepositoryAdapter infrastructures = Mockito.mock(InfrastructureRepositoryAdapter.class);
    private final MinioManagedBucketInfrastructureAdapter adapter = new MinioManagedBucketInfrastructureAdapter(this.infrastructures);

    @BeforeAll
    @SuppressWarnings("resource")
    static void start() {
        minio = new GenericContainer<>(DockerImageName.parse(CountingMinio.IMAGE))
                .withEnv(Map.of("MINIO_ROOT_USER", CountingMinio.ACCESS_KEY, "MINIO_ROOT_PASSWORD", CountingMinio.SECRET_KEY))
                .withCommand("server", "/data")
                .withExposedPorts(9000)
                .waitingFor(Wait.forHttp("/minio/health/live").forPort(9000).withStartupTimeout(Duration.ofMinutes(2)));
        minio.start();
        String host = "localhost".equals(minio.getHost()) ? "127.0.0.1" : minio.getHost();
        endpoint = "http://" + host + ":" + minio.getMappedPort(9000);
        client = MinioClient.builder().endpoint(endpoint).credentials(CountingMinio.ACCESS_KEY, CountingMinio.SECRET_KEY).build();
        admin = MinioAdminClient.builder().endpoint(endpoint).credentials(CountingMinio.ACCESS_KEY, CountingMinio.SECRET_KEY).build();
    }

    @AfterAll
    static void stop() {
        if (minio != null) {
            minio.stop();
        }
    }

    private static Secret secret(String value) {
        Secret s = new Secret();
        s.setData(Base64.getEncoder().encodeToString(value.getBytes(StandardCharsets.UTF_8)));
        return s;
    }

    private Bucket bucket(String name) {
        this.tenant.setId("acme");
        ManagedS3Uri uri = new ManagedS3Uri();
        uri.setPath("s3://" + name);
        uri.setInfrastructureId("infra-1");
        Bucket bucket = new Bucket();
        bucket.setId(name);
        bucket.setUri(uri);
        Infrastructure infrastructure = new Infrastructure();
        infrastructure.setId("infra-1");
        graal.systems.core.Metadata metadata = new graal.systems.core.Metadata();
        metadata.any().put(ManagedBucketStorage.ENDPOINT, endpoint);
        metadata.any().put(ManagedBucketStorage.ACCESS_ID, CountingMinio.ACCESS_KEY);
        metadata.any().put(ManagedBucketStorage.ACCESS_SECRET, CountingMinio.SECRET_KEY);
        infrastructure.setMetadata(metadata);
        Mockito.when(this.infrastructures.findInfrastructureById(this.tenant, "infra-1")).thenReturn(Mono.just(infrastructure));
        return bucket;
    }

    private Bucket created(String name) throws Exception {
        Bucket bucket = bucket(name);
        this.adapter.createManagedBucket(this.tenant, bucket, secret("acme-" + name), secret(name + "-secret-value")).block();
        client.putObject(PutObjectArgs.builder().bucket(name).object("a/b.txt")
                .stream(new ByteArrayInputStream(new byte[]{1}), 1, -1).build());
        return bucket;
    }

    private static boolean exists(String bucket) throws Exception {
        return client.bucketExists(BucketExistsArgs.builder().bucket(bucket).build());
    }

    private static boolean policy(String name) throws Exception {
        return admin.listCannedPolicies().containsKey(name);
    }

    @Test
    @DisplayName("the objects, the bucket, its account and its policy go; another bucket's account and policy stay")
    void everythingOfTheBucketGoes() throws Exception {
        Bucket gone = created("gone");
        created("gone-2");

        this.adapter.deleteManagedBucket(this.tenant, gone).block();

        assertThat(exists("gone")).isFalse();
        assertThat(admin.listUsers()).doesNotContainKey("acme-gone").containsKey("acme-gone-2");
        assertThat(policy("gone-policy")).isFalse();
        assertThat(policy("gone-2-policy")).isTrue();
        assertThat(exists("gone-2")).isTrue();

        // Again: every piece is missing, none is an error.
        this.adapter.deleteManagedBucket(this.tenant, gone).block();
    }

    @Test
    @DisplayName("an account attached to the policy by hand is not ours to delete")
    void accountAddedByHandStays() throws Exception {
        Bucket shared = created("shared");
        admin.addUser("second-key", UserInfo.Status.ENABLED, "second-secret-value", null, null);
        admin.setPolicy("second-key", false, "shared-policy");
        ListAppender<ILoggingEvent> logs = new ListAppender<>();
        logs.start();
        Logger logger = (Logger) LoggerFactory.getLogger(MinioManagedBucketInfrastructureAdapter.class);
        logger.addAppender(logs);
        try {
            this.adapter.deleteManagedBucket(this.tenant, shared).block();
        } finally {
            logger.detachAppender(logs);
        }

        assertThat(exists("shared")).isFalse();
        assertThat(admin.listUsers()).doesNotContainKey("acme-shared").containsKey("second-key");
        // MinIO refuses to remove a policy that somebody still holds: it stays, and the log names it.
        assertThat(policy("shared-policy")).isTrue();
        assertThat(logs.list).extracting(ILoggingEvent::getFormattedMessage)
                .anyMatch(m -> m.contains("policy shared-policy not removed, it remains"));
    }

    @Test
    @DisplayName("the bucket's account goes even with a second policy")
    void accountWithASecondPolicyGoes() throws Exception {
        Bucket two = created("two");
        admin.setPolicy("acme-two", false, "two-policy,readonly");

        this.adapter.deleteManagedBucket(this.tenant, two).block();

        assertThat(admin.listUsers()).doesNotContainKey("acme-two");
        assertThat(policy("two-policy")).isFalse();
        assertThat(policy("readonly")).isTrue();
    }

    @Test
    @DisplayName("the bucket is already gone: its user and its policy still go")
    void bucketAlreadyGone() throws Exception {
        Bucket lost = bucket("lost");
        this.adapter.createManagedBucket(this.tenant, lost, secret("acme-lost"), secret("lost-secret-value")).block();
        client.removeBucket(RemoveBucketArgs.builder().bucket("lost").build());

        this.adapter.deleteManagedBucket(this.tenant, lost).block();

        assertThat(admin.listUsers()).doesNotContainKey("acme-lost");
        assertThat(policy("lost-policy")).isFalse();
    }
}
