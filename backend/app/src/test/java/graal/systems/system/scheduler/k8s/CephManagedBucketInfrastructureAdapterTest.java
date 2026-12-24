package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.InternalException;
import graal.systems.core.Metadata;
import graal.systems.core.Secret;
import graal.systems.core.Tenant;
import graal.systems.system.Bucket;
import graal.systems.system.Infrastructure;
import graal.systems.system.ManagedBucketStorage;
import graal.systems.system.ManagedS3Uri;
import graal.systems.system.adapter.InfrastructureRepositoryAdapter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The managed bucket on a Ceph RGW (2026-10-30), against {@link FakeRgw}: a stateful in-memory RGW whose S3 only
 * accepts requests signed by a known key. Proves the LOGIC (user dedicated to the bucket's keys, owner of the
 * bucket, signed proof, removal on failure, explicit errors, no rotation, idempotence, boundedElastic), not the
 * RGW dialect: not verified against a real RGW.
 */
class CephManagedBucketInfrastructureAdapterTest {

    private static final String ACCESS = "t1-b1";
    private static final String SECRET = "s".repeat(60);
    private static final String UID = "mb-t1-b1";

    private final Tenant tenant = new Tenant();
    private final InfrastructureRepositoryAdapter infrastructures = Mockito.mock(InfrastructureRepositoryAdapter.class);
    private final CephManagedBucketInfrastructureAdapter adapter = new CephManagedBucketInfrastructureAdapter(this.infrastructures);
    private final FakeRgw rgw = new FakeRgw();
    private Infrastructure infrastructure;

    @BeforeEach
    void before() {
        this.tenant.setId("t1");
        this.infrastructure = new Infrastructure();
        this.infrastructure.setId("infra-ceph");
        Metadata metadata = new Metadata();
        metadata.set(ManagedBucketStorage.TYPE, "ceph");
        metadata.set(ManagedBucketStorage.ENDPOINT, "http://rgw.test");
        metadata.set(ManagedBucketStorage.ACCESS_ID, "rgw-admin");
        metadata.set(ManagedBucketStorage.ACCESS_SECRET, "rgw-admin-secret-for-tests");
        this.infrastructure.setMetadata(metadata);
        Mockito.when(this.infrastructures.findInfrastructureById(this.tenant, "infra-ceph")).thenAnswer(i -> Mono.just(this.infrastructure));
        this.adapter.setConnections(this.rgw);
    }

    @AfterEach
    void after() {
        this.adapter.close();
    }

    private static Bucket bucket() {
        ManagedS3Uri uri = new ManagedS3Uri();
        uri.setPath("s3://b1");
        uri.setInfrastructureId("infra-ceph");
        Bucket bucket = new Bucket();
        bucket.setId("b1");
        bucket.setUri(uri);
        return bucket;
    }

    private static Secret secret(String clear) {
        Secret secret = new Secret();
        secret.setData(Base64.getEncoder().encodeToString(clear.getBytes(StandardCharsets.UTF_8)));
        return secret;
    }

    private Bucket create() {
        return this.adapter.createManagedBucket(this.tenant, bucket(), secret(ACCESS), secret(SECRET)).block();
    }

    private static Consumer<InternalException> code(String code, String... inMessage) {
        return e -> {
            assertThat(e.getError().getCode()).as(e.getError().getMessage()).isEqualTo(code);
            if (inMessage.length > 0) {
                assertThat(e.getError().getMessage()).contains(inMessage);
            }
        };
    }

    @Test
    @DisplayName("a dedicated RGW user carries THE bucket's keys, owns the bucket, and the signed proof is done")
    void createsADedicatedUserOwningTheBucket() {
        assertThat(create()).isNotNull();

        assertThat(this.rgw.users).containsExactly(java.util.Map.entry(UID, new FakeRgw.Key(ACCESS, SECRET)));
        assertThat(this.rgw.maxBuckets).containsEntry(UID, "1");
        assertThat(this.rgw.buckets).containsExactly(java.util.Map.entry("b1", UID));
        assertThat(this.rgw.calls).containsSubsequence("createUser " + UID, "s3:createBucket b1", "s3:headBucket b1");
        assertThat(this.rgw.adminEndpoints).containsOnly("http://rgw.test as rgw-admin");
        // OkHttp and join(): never on the caller's thread, always on boundedElastic.
        assertThat(this.rgw.threads).isNotEmpty().allMatch(t -> t.startsWith("boundedElastic"));
    }

    @Test
    @DisplayName("an administration that answers 2xx without doing anything: explicit 400, nothing is left (SeaweedFS lesson)")
    void anAdministrationThatDoesNothingIsCaught() {
        this.rgw.mode = FakeRgw.Mode.ADMIN_NOOP;

        assertThatThrownBy(this::create).isInstanceOfSatisfying(InternalException.class,
                code("BUCKET_STORAGE_REFUSED", "InvalidAccessKeyId", "403", "b1"));
        assertThat(this.rgw.users).isEmpty();
        assertThat(this.rgw.buckets).isEmpty();
    }

    @Test
    @DisplayName("HeadBucket proof refused: the bucket AND the user are removed, explicit 400")
    void aRefusedProofRollsBack() {
        this.rgw.mode = FakeRgw.Mode.HEAD_DENIED;

        assertThatThrownBy(this::create).isInstanceOfSatisfying(InternalException.class,
                code("BUCKET_STORAGE_REFUSED", "HeadBucket", "403", "b1"));
        assertThat(this.rgw.users).isEmpty();
        assertThat(this.rgw.buckets).isEmpty();
        assertThat(this.rgw.calls).contains("removeBucket b1", "removeUser " + UID);
    }

    @Test
    @DisplayName("no /admin API at the endpoint (MinIO, SeaweedFS): 400 that names custom-blob-storage-type, not a success")
    void noAdministrationApiIsNamed() {
        this.rgw.mode = FakeRgw.Mode.ADMIN_ABSENT;

        assertThatThrownBy(this::create).isInstanceOfSatisfying(InternalException.class,
                code("BUCKET_STORAGE_REFUSED", "no RGW administration API", "infra-ceph", ManagedBucketStorage.TYPE));
        assertThat(this.rgw.calls).noneMatch(c -> c.startsWith("s3:"));
    }

    @Test
    @DisplayName("administration keys without caps: explicit 400 with the caps hint, no S3 request")
    void forbiddenAdministrationIsNamed() {
        this.rgw.mode = FakeRgw.Mode.ADMIN_FORBIDDEN;

        assertThatThrownBy(this::create).isInstanceOfSatisfying(InternalException.class,
                code("BUCKET_STORAGE_REFUSED", "AccessDenied", "users=*;buckets=*"));
        assertThat(this.rgw.calls).noneMatch(c -> c.startsWith("s3:"));
    }

    @Test
    @DisplayName("RGW unreachable: 503 SERVICE_UNAVAILABLE, not a 500 or the client's message")
    void anOutageIs503() {
        this.rgw.mode = FakeRgw.Mode.ADMIN_DOWN;

        assertThatThrownBy(this::create).isInstanceOfSatisfying(InternalException.class,
                code("SERVICE_UNAVAILABLE", "infra-ceph"));
    }

    @Test
    @DisplayName("S3 unreachable after the user is created: 503, and the user is removed")
    void anS3OutageRollsTheUserBack() {
        this.rgw.mode = FakeRgw.Mode.S3_DOWN;

        assertThatThrownBy(this::create).isInstanceOfSatisfying(InternalException.class, code("SERVICE_UNAVAILABLE"));
        assertThat(this.rgw.users).isEmpty();
    }

    @Test
    @DisplayName("rerun: a user that already carries THESE keys and its bucket are kept, no key rewritten")
    void aRetryKeepsUserAndBucket() {
        create();
        this.rgw.calls.clear();

        create();

        assertThat(this.rgw.users).containsExactly(java.util.Map.entry(UID, new FakeRgw.Key(ACCESS, SECRET)));
        assertThat(this.rgw.buckets).containsExactly(java.util.Map.entry("b1", UID));
        assertThat(this.rgw.calls).noneMatch(c -> c.startsWith("remove") || c.startsWith("modify") || c.startsWith("createS3Credential"));
    }

    @Test
    @DisplayName("a user with the same uid and OTHER keys: explicit refusal, it is neither modified nor deleted")
    void aUserWithOtherKeysIsNeverTouched() {
        this.rgw.users.put(UID, new FakeRgw.Key("other", "other-secret"));

        assertThatThrownBy(this::create).isInstanceOfSatisfying(InternalException.class,
                code("BUCKET_STORAGE_REFUSED", "UserAlreadyExists", UID));
        assertThat(this.rgw.users).containsEntry(UID, new FakeRgw.Key("other", "other-secret"));
        assertThat(this.rgw.calls).noneMatch(c -> c.startsWith("remove"));
    }

    @Test
    @DisplayName("a bucket of the same name with ANOTHER owner: refused, it stays intact, our user goes")
    void aForeignBucketIsRefused() {
        this.rgw.buckets.put("b1", "someone-else");

        assertThatThrownBy(this::create).isInstanceOfSatisfying(InternalException.class,
                code("BUCKET_STORAGE_REFUSED", "BucketAlreadyExists"));
        assertThat(this.rgw.buckets).containsExactly(java.util.Map.entry("b1", "someone-else"));
        assertThat(this.rgw.users).isEmpty();
    }

    @Test
    @DisplayName("deletion: bucket (with its objects) then user, on boundedElastic; replayed, it succeeds")
    void deleteRemovesBucketThenUserIdempotently() {
        create();
        this.rgw.threads.clear();

        this.adapter.deleteManagedBucket(this.tenant, bucket()).block();
        assertThat(this.rgw.users).isEmpty();
        assertThat(this.rgw.buckets).isEmpty();
        assertThat(this.rgw.calls).containsSubsequence("removeBucket b1", "removeUser " + UID);
        assertThat(this.rgw.threads).isNotEmpty().allMatch(t -> t.startsWith("boundedElastic"));

        this.adapter.deleteManagedBucket(this.tenant, bucket()).block();
    }

    @Test
    @DisplayName("deletion during an outage: 503, so that the row remains and it can be replayed")
    void deleteDuringAnOutageIs503() {
        create();
        this.rgw.mode = FakeRgw.Mode.ADMIN_DOWN;

        assertThatThrownBy(() -> this.adapter.deleteManagedBucket(this.tenant, bucket()).block())
                .isInstanceOfSatisfying(InternalException.class, code("SERVICE_UNAVAILABLE"));
        assertThat(this.rgw.users).containsKey(UID);
    }

    @Test
    @DisplayName("infrastructure without metadata: explicit 400 at creation, deletion succeeds without calling anything")
    void anInfrastructureWithoutStorage() {
        this.infrastructure.setMetadata(null);

        assertThatThrownBy(this::create).isInstanceOfSatisfying(InternalException.class,
                code("INFRASTRUCTURE_CONFIGURATION_ERROR", ManagedBucketStorage.ACCESS_SECRET));
        this.adapter.deleteManagedBucket(this.tenant, bucket()).block();
        assertThat(this.rgw.calls).isEmpty();
    }
}
