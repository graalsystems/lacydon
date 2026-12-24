package graal.systems.tenant.adapter.kubernetes;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.common.config.PlatformDefaultConfig;
import graal.systems.core.InternalException;
import graal.systems.core.Metadata;
import graal.systems.core.Tenant;
import graal.systems.core.adapter.TenantSecretStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.twonote.rgwadmin4j.RgwAdmin;
import org.twonote.rgwadmin4j.impl.RgwAdminException;
import org.twonote.rgwadmin4j.model.S3Credential;
import org.twonote.rgwadmin4j.model.User;
import software.amazon.awssdk.services.s3.S3AsyncClient;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A tenant's object storage on Ceph.
 *
 * <p>This test replaces a {@code @Test} whose body was <strong>entirely commented out</strong>
 * — JUnit 4 in a JUnit 5 module, which therefore did not even run. The dev and prod adapter
 * had, in other words, no coverage; and it is the first call that goes out after a
 * deployment ({@code POST /tenants}).
 *
 * <p>It does not talk to a real RGW: it mocks {@code RgwAdmin} through the
 * {@code rgwAdmin(endpoint)} seam and the S3 client through {@code s3Client(metadata, prefix)}. What it
 * proves is therefore the adapter's <strong>logic</strong>, not the RGW's dialect. The first
 * tenant creation on {@code dev} remains the measurement that counts.
 */
class CephTenantPlatformAdapterTests {

    private RgwAdmin rgw;
    private S3AsyncClient s3;
    private TenantSecretStore vault;
    private Map<String, String> defaultValues;
    private List<String> seenEndpoints;
    private CephTenantPlatformAdapter adapter;

    @BeforeEach
    void before() {
        this.rgw = mock(RgwAdmin.class);
        this.s3 = mock(S3AsyncClient.class, org.mockito.Mockito.RETURNS_DEEP_STUBS);
        this.vault = mock(TenantSecretStore.class);
        this.defaultValues = new HashMap<>();
        this.defaultValues.put("libraries-blob-storage-endpoint-internal", "http://10.0.40.1");
        this.defaultValues.put("projects-blob-storage-endpoint-internal", "http://10.0.40.1");
        this.defaultValues.put("datalake-blob-storage-endpoint-internal", "http://10.0.40.1");
        this.seenEndpoints = new ArrayList<>();

        PlatformDefaultConfig config = new PlatformDefaultConfig();
        config.setMetadatas(this.defaultValues);

        this.adapter = new CephTenantPlatformAdapter(this.vault, config) {
            @Override
            RgwAdmin rgwAdmin(String endpoint) {
                CephTenantPlatformAdapterTests.this.seenEndpoints.add(endpoint);
                return CephTenantPlatformAdapterTests.this.rgw;
            }

            @Override
            public S3AsyncClient s3Client(Metadata metadata, String prefix) {
                return CephTenantPlatformAdapterTests.this.s3;
            }

            @Override
            void checkAccess(Tenant tenant, String bucket, S3AsyncClient asTenant) {
                // The proof is tested by its own test, further down; here we do not want a
                // HeadBucket on a deep mock.
            }
        };
        ReflectionTestUtils.setField(this.adapter, "adminAccessKey", "key-admin");
        ReflectionTestUtils.setField(this.adapter, "adminSecretKey", "secret-admin");
    }

    private static Tenant tenant() {
        Tenant t = new Tenant();
        t.setId("energie-demo");
        t.setName("Energie Demo");
        return t;
    }

    private static User userWithKey(String access, String secret) {
        S3Credential credential = new S3Credential();
        ReflectionTestUtils.setField(credential, "accessKey", access);
        ReflectionTestUtils.setField(credential, "secretKey", secret);
        User user = new User();
        ReflectionTestUtils.setField(user, "s3Credentials", List.of(credential));
        return user;
    }

    @Test
    @DisplayName("S3 client of a tenant without storage credentials: 400 TENANT_CONFIGURATION_ERROR, not an NPE (2026-10-03)")
    void aTenantWithoutStorageCredentialsIsNamed() {
        CephTenantPlatformAdapter real = new CephTenantPlatformAdapter(this.vault, new PlatformDefaultConfig());
        assertThatThrownBy(() -> real.s3Client(new Metadata(), "libraries"))
                .isInstanceOf(InternalException.class)
                .hasMessageContaining("TENANT_CONFIGURATION_ERROR");
    }

    @Test
    @DisplayName("the missing endpoint is NAMED, instead of calling the literal URL 'null/admin'")
    void aMissingEndpointIsNamed() {
        this.defaultValues.clear();

        // BARE `InternalException`, not wrapped: that is what makes a 400 that NAMES the defect
        // rather than a 500 `UNKNOWN`.
        assertThatThrownBy(() -> this.adapter.createTenantResources(tenant()).block())
                .isInstanceOf(InternalException.class)
                .hasMessageContaining("TENANT_CONFIGURATION_ERROR");
        // The point that counts: we NEVER built an administration client.
        assertThat(this.seenEndpoints).isEmpty();
    }

    @Test
    @DisplayName("both buckets are created, and the credentials are SEALED, never in clear")
    void bothBucketsAreCreatedAndCredentialsSealed() {
        when(this.rgw.createUser(anyString(), any())).thenReturn(userWithKey("AK", "SK"));

        Tenant created = this.adapter.createTenantResources(tenant()).block();

        assertThat(created).isNotNull();
        assertThat(created.getMetadata().any())
                .containsEntry("libraries-blob-storage-bucket", "energie-demo-libraries")
                .containsEntry("projects-blob-storage-bucket", "energie-demo-projects");
        // Sealed by the port (ADR 0015), for both prefixes and both values.
        verify(this.vault).sealInto(created, "libraries-blob-storage-access-id", "AK");
        verify(this.vault).sealInto(created, "libraries-blob-storage-access-secret", "SK");
        verify(this.vault).sealInto(created, "projects-blob-storage-access-id", "AK");
        verify(this.vault).sealInto(created, "projects-blob-storage-access-secret", "SK");
    }

    @Test
    @DisplayName("a user that already exists is READ BACK, not recreated")
    void anExistingUserIsReRead() {
        when(this.rgw.createUser(anyString(), any())).thenThrow(new RgwAdminException(409, "UserAlreadyExists"));
        when(this.rgw.getUserInfo("energie-demo")).thenReturn(Optional.of(userWithKey("AK2", "SK2")));

        Tenant created = this.adapter.createTenantResources(tenant()).block();

        assertThat(created).isNotNull();
        verify(this.vault).sealInto(created, "libraries-blob-storage-access-id", "AK2");
    }

    @Test
    @DisplayName("“already exists” then not found: EXPLICIT error, not a NoSuchElementException")
    void anExistingUserThatCannotBeReadIsNamed() {
        when(this.rgw.createUser(anyString(), any())).thenThrow(new RgwAdminException(409, "UserAlreadyExists"));
        when(this.rgw.getUserInfo("energie-demo")).thenReturn(Optional.empty());

        assertThatThrownBy(() -> this.adapter.createTenantResources(tenant()).block())
                .isInstanceOf(InternalException.class);
    }

    @Test
    @DisplayName("a user WITHOUT an S3 key: explicit error, not an IndexOutOfBoundsException")
    void aUserWithoutAnS3KeyIsNamed() {
        User withoutKey = new User();
        ReflectionTestUtils.setField(withoutKey, "s3Credentials", List.of());
        when(this.rgw.createUser(anyString(), any())).thenReturn(withoutKey);

        assertThatThrownBy(() -> this.adapter.createTenantResources(tenant()).block())
                .isInstanceOf(InternalException.class);
        verify(this.vault, never()).sealInto(any(), anyString(), anyString());
    }

    @Test
    @DisplayName("deletion removes the THREE buckets (lake included) AND the RGW user, which survived")
    void deletionRemovesTheUserToo() {
        this.adapter.deleteTenantResources(tenant()).block();

        verify(this.rgw).removeBucket("energie-demo-libraries");
        verify(this.rgw).removeBucket("energie-demo-projects");
        verify(this.rgw).removeBucket("energie-demo-datalake");
        // The defect: the user remained, with valid S3 keys.
        verify(this.rgw).removeUser("energie-demo");
    }

    @Test
    @DisplayName("a bucket already absent does not prevent removing the user (idempotence)")
    void anAlreadyAbsentBucketDoesNotStopTheUserRemoval() {
        org.mockito.Mockito.doThrow(new RgwAdminException(404, "NoSuchBucket"))
                .when(this.rgw).removeBucket(anyString());

        this.adapter.deleteTenantResources(tenant()).block();

        verify(this.rgw).removeUser("energie-demo");
    }

    @Test
    @DisplayName("the proof: a refused HeadBucket makes creation FAIL, instead of letting it through")
    void aRefusedHeadBucketFailsTheCreation() {
        // We take the adapter WITHOUT neutralizing `verifierAcces`: it is what we are testing.
        PlatformDefaultConfig config = new PlatformDefaultConfig();
        config.setMetadatas(this.defaultValues);
        CephTenantPlatformAdapter reel = new CephTenantPlatformAdapter(this.vault, config);
        S3AsyncClient refuse = mock(S3AsyncClient.class);
        when(refuse.headBucket(any(software.amazon.awssdk.services.s3.model.HeadBucketRequest.class)))
                .thenThrow(new RuntimeException("403 Forbidden"));

        assertThatThrownBy(() -> reel.checkAccess(tenant(), "energie-demo-libraries", refuse))
                .isInstanceOf(InternalException.class);
    }

    @Test
    @DisplayName("reprovisioning: a bucket already OWNED by the tenant is kept; one of ANOTHER owner is refused, named")
    void anOwnBucketIsKeptAForeignOneIsRefused() {
        CephTenantPlatformAdapter real = new CephTenantPlatformAdapter(this.vault, new PlatformDefaultConfig());
        S3AsyncClient client = mock(S3AsyncClient.class);
        software.amazon.awssdk.services.s3.model.CreateBucketRequest request =
                software.amazon.awssdk.services.s3.model.CreateBucketRequest.builder().bucket("energie-demo-libraries").build();

        when(client.createBucket(request)).thenReturn(java.util.concurrent.CompletableFuture.failedFuture(
                software.amazon.awssdk.services.s3.model.BucketAlreadyOwnedByYouException.builder().message("owned").build()));
        real.createBucketIfAbsent(client, request);

        when(client.createBucket(request)).thenReturn(java.util.concurrent.CompletableFuture.failedFuture(
                software.amazon.awssdk.services.s3.model.BucketAlreadyExistsException.builder().message("taken").build()));
        assertThatThrownBy(() -> real.createBucketIfAbsent(client, request))
                .isInstanceOf(graal.systems.core.InternalException.class)
                .hasMessageContaining("energie-demo-libraries").hasMessageContaining("another owner");
    }

    @Test
    @DisplayName("reprovisioning: on the second call, NEITHER user creation NOR key generation (keys in place accepted)")
    void aSecondCallTouchesNoUserNorKey() {
        when(this.rgw.createUser(anyString(), any())).thenReturn(userWithKey("AK", "SK"));
        Tenant t = tenant();

        this.adapter.createTenantResources(t).block();
        org.mockito.Mockito.verify(this.rgw, org.mockito.Mockito.times(3)).createUser(anyString(), any());

        // the keys are in the metadata and the signed HeadBucket passes (mocked S3 client): nothing moves
        this.adapter.createTenantResources(t).block();
        org.mockito.Mockito.verify(this.rgw, org.mockito.Mockito.times(3)).createUser(anyString(), any());
        org.mockito.Mockito.verify(this.rgw, org.mockito.Mockito.never()).getUserInfo(anyString());
    }

    @Test
    @DisplayName("reprovisioning: a failure while checking the keys fails WITHOUT touching the user")
    void anOutageNeverRotatesKeys() {
        Tenant t = tenant();
        t.setMetadata(new Metadata());
        t.getMetadata().set("libraries-blob-storage-access-id", "AK");
        t.getMetadata().set("libraries-blob-storage-access-secret", "SK");
        when(this.s3.headBucket(any(software.amazon.awssdk.services.s3.model.HeadBucketRequest.class)))
                .thenReturn(java.util.concurrent.CompletableFuture.failedFuture(new java.io.IOException("connection refused")));

        assertThatThrownBy(() -> this.adapter.createTenantResources(t).block()).hasMessageContaining("credentials check failed");
        org.mockito.Mockito.verify(this.rgw, org.mockito.Mockito.never()).createUser(anyString(), any());
    }

    // ── The data lake (2026-10-30): stateful RGW, REAL S3 client on an HTTP port ────────────────────

    private static final String SALT = "0123456789abcdef0123456789abcdef";

    /** The prod adapter, except the RGW administration, plugged into the fake. */
    private static CephTenantPlatformAdapter onFake(FakeTenantRgw rgw, TenantSecretStore store) {
        PlatformDefaultConfig config = new PlatformDefaultConfig();
        Map<String, String> platform = new HashMap<>();
        for (String prefix : TenantBuckets.PREFIXES) {
            platform.put(prefix + "-blob-storage-type", "s3");
            platform.put(prefix + "-blob-storage-region", "us-east-1");
            platform.put(prefix + "-blob-storage-path-style-access", "true");
            platform.put(prefix + "-blob-storage-ssl", "false");
            platform.put(prefix + "-blob-storage-endpoint-internal", rgw.endpoint());
            platform.put(prefix + "-blob-storage-endpoint", rgw.endpoint());
        }
        config.setMetadatas(platform);
        CephTenantPlatformAdapter adapter = new CephTenantPlatformAdapter(store, config);
        adapter.init();
        adapter.setRgwAdmins(endpoint -> rgw.admin());
        return adapter;
    }

    /** A tenant as the registry returns it: libraries/projects defaults set, secrets OPENED. */
    private static Tenant asRead(Tenant source, FakeTenantRgw rgw, graal.systems.core.secrets.EncryptedMetadataTenantSecretStore store) {
        Tenant t = tenant();
        t.setMetadata(new Metadata());
        if (source != null) {
            source.getMetadata().any().forEach((k, v) -> t.getMetadata().set(k,
                    v instanceof String text && store.isSealed(text) ? store.open(source, k, text) : v));
        }
        for (String prefix : List.of("libraries", "projects")) {
            Map<String, String> defaults = Map.of("type", "s3", "region", "us-east-1", "path-style-access", "true",
                    "ssl", "false", "endpoint-internal", rgw.endpoint(), "endpoint", rgw.endpoint());
            defaults.forEach((suffix, value) -> {
                if (t.getMetadata().any().get(prefix + "-blob-storage-" + suffix) == null) {
                    t.getMetadata().set(prefix + "-blob-storage-" + suffix, value);
                }
            });
        }
        return t;
    }

    /** A tenant from before the lake: RGW user, two buckets, keys in place (reread by the registry). */
    private static Tenant beforeTheLake(FakeTenantRgw rgw, graal.systems.core.secrets.EncryptedMetadataTenantSecretStore store) {
        rgw.user("energie-demo", "AK0", "SK0");
        rgw.buckets.put("energie-demo-libraries", "energie-demo");
        rgw.buckets.put("energie-demo-projects", "energie-demo");
        Tenant t = asRead(null, rgw, store);
        for (String prefix : List.of("libraries", "projects")) {
            t.getMetadata().set(prefix + "-blob-storage-access-id", "AK0");
            t.getMetadata().set(prefix + "-blob-storage-access-secret", "SK0");
            t.getMetadata().set(prefix + "-blob-storage-bucket", "energie-demo-" + prefix);
        }
        return t;
    }

    private static String opened(Tenant t, graal.systems.core.secrets.EncryptedMetadataTenantSecretStore store, String key) {
        Object v = t.getMetadata().any().get(key);
        return v instanceof String text && store.isSealed(text) ? store.open(t, key, text) : (v == null ? null : v.toString());
    }

    @Test
    @DisplayName("lake: a NEW tenant receives <id>-datalake, on the same user and the same key, sealed, and its settings")
    void aNewTenantGetsItsDataLake() {
        var store = new graal.systems.core.secrets.EncryptedMetadataTenantSecretStore(SALT);
        try (FakeTenantRgw rgw = new FakeTenantRgw()) {
            Tenant t = onFake(rgw, store).createTenantResources(asRead(null, rgw, store)).block();

            assertThat(rgw.buckets).containsEntry("energie-demo-libraries", "energie-demo")
                    .containsEntry("energie-demo-projects", "energie-demo")
                    .containsEntry("energie-demo-datalake", "energie-demo");
            assertThat(rgw.generatedKeys).as("a single key for the three buckets").hasValue(1);
            assertThat(t.getMetadata().any())
                    .containsEntry("datalake-blob-storage-bucket", "energie-demo-datalake")
                    .containsEntry("datalake-blob-storage-type", "s3")
                    .containsEntry("datalake-blob-storage-region", "us-east-1")
                    .containsEntry("datalake-blob-storage-path-style-access", "true")
                    .containsEntry("datalake-blob-storage-endpoint-internal", rgw.endpoint());
            assertThat(t.getMetadata().any().get("datalake-blob-storage-access-secret").toString()).startsWith("enc:");
            assertThat(opened(t, store, "datalake-blob-storage-access-id")).isEqualTo(rgw.users.get("energie-demo").access());
            assertThat(graal.systems.core.TenantStorage.missing(t.getMetadata(), "datalake")).isNull();
        }
    }

    @Test
    @DisplayName("lake: reprovisioning ADDS it to an existing tenant without rotating any key; the second call touches nothing")
    void reprovisionAddsTheDataLakeThenTouchesNothing() {
        var store = new graal.systems.core.secrets.EncryptedMetadataTenantSecretStore(SALT);
        try (FakeTenantRgw rgw = new FakeTenantRgw()) {
            CephTenantPlatformAdapter adapter = onFake(rgw, store);
            Tenant t = adapter.createTenantResources(beforeTheLake(rgw, store)).block();

            assertThat(rgw.buckets).containsEntry("energie-demo-datalake", "energie-demo");
            assertThat(rgw.generatedKeys).as("no key generated").hasValue(0);
            assertThat(rgw.users.get("energie-demo")).isEqualTo(new FakeTenantRgw.Key("AK0", "SK0"));
            assertThat(opened(t, store, "libraries-blob-storage-access-secret")).as("key in place, unchanged").isEqualTo("SK0");
            assertThat(opened(t, store, "datalake-blob-storage-access-id")).isEqualTo("AK0");
            assertThat(opened(t, store, "datalake-blob-storage-access-secret")).isEqualTo("SK0");
            assertThat(rgw.adminCalls).as("only the lake goes through administration (user read back)")
                    .containsExactly("createUser energie-demo", "getUserInfo energie-demo");

            // second call: on the object as is (sealed keys), then reread by the registry (open keys)
            Map<String, Object> before = new HashMap<>();
            Tenant reread = asRead(t, rgw, store);
            reread.getMetadata().any().forEach(before::put);
            adapter.createTenantResources(t).block();
            Tenant again = adapter.createTenantResources(reread).block();
            assertThat(rgw.adminCalls).as("no administration on the second call").hasSize(2);
            assertThat(rgw.generatedKeys).hasValue(0);
            assertThat(rgw.buckets).hasSize(3);
            assertThat(again.getMetadata().any()).as("nothing rewritten").isEqualTo(before);
        }
    }

    @Test
    @DisplayName("lake set up by hand (dev) whose keys WORK: kept as is, bucket, region and keys; no <id>-datalake")
    void aWorkingHandSetDataLakeIsKept() {
        var store = new graal.systems.core.secrets.EncryptedMetadataTenantSecretStore(SALT);
        try (FakeTenantRgw rgw = new FakeTenantRgw()) {
            Tenant t = beforeTheLake(rgw, store);
            rgw.user("lac-share", "AKL", "SKL");
            rgw.buckets.put("lac-common", "lac-share");
            Map<String, String> handSet = Map.of("datalake-blob-storage-type", "s3", "datalake-blob-storage-bucket", "lac-common",
                    "datalake-blob-storage-access-id", "AKL", "datalake-blob-storage-access-secret", "SKL",
                    "datalake-blob-storage-region", "eu-west-1", "datalake-blob-storage-path-style-access", "true",
                    "datalake-blob-storage-endpoint-internal", rgw.endpoint());
            handSet.forEach(t.getMetadata()::set);

            Tenant after = onFake(rgw, store).createTenantResources(t).block();

            handSet.forEach((k, v) -> assertThat(after.getMetadata().any()).containsEntry(k, v));
            assertThat(rgw.buckets).doesNotContainKey("energie-demo-datalake");
            assertThat(rgw.adminCalls).isEmpty();
        }
    }

    @Test
    @DisplayName("lake set up by hand whose keys are REFUSED: recreated on the platform (<id>-datalake), platform settings")
    void aRefusedHandSetDataLakeIsRecreated() {
        var store = new graal.systems.core.secrets.EncryptedMetadataTenantSecretStore(SALT);
        try (FakeTenantRgw rgw = new FakeTenantRgw()) {
            Tenant t = beforeTheLake(rgw, store);
            Map.of("datalake-blob-storage-type", "s3", "datalake-blob-storage-bucket", "lac-lost",
                    "datalake-blob-storage-access-id", "AK-UNKNOWN", "datalake-blob-storage-access-secret", "x",
                    "datalake-blob-storage-region", "eu-west-1", "datalake-blob-storage-path-style-access", "true",
                    "datalake-blob-storage-endpoint-internal", rgw.endpoint()).forEach(t.getMetadata()::set);

            Tenant after = onFake(rgw, store).createTenantResources(t).block();

            assertThat(after.getMetadata().any()).containsEntry("datalake-blob-storage-bucket", "energie-demo-datalake")
                    .containsEntry("datalake-blob-storage-region", "us-east-1");
            assertThat(opened(after, store, "datalake-blob-storage-access-id")).isEqualTo("AK0");
            assertThat(rgw.buckets).containsEntry("energie-demo-datalake", "energie-demo");
            assertThat(rgw.generatedKeys).hasValue(0);
        }
    }

    @Test
    @DisplayName("lake: a FAILURE of its endpoint fails the call without rewriting or administering anything")
    void anOutageOfTheDataLakeRewritesNothing() {
        var store = new graal.systems.core.secrets.EncryptedMetadataTenantSecretStore(SALT);
        try (FakeTenantRgw rgw = new FakeTenantRgw()) {
            FakeTenantRgw down = new FakeTenantRgw();
            String downEndpoint = down.endpoint();
            down.close();
            Tenant t = beforeTheLake(rgw, store);
            Map.of("datalake-blob-storage-type", "s3", "datalake-blob-storage-bucket", "lac-common",
                    "datalake-blob-storage-access-id", "AKL", "datalake-blob-storage-access-secret", "SKL",
                    "datalake-blob-storage-region", "eu-west-1", "datalake-blob-storage-path-style-access", "true",
                    "datalake-blob-storage-endpoint-internal", downEndpoint).forEach(t.getMetadata()::set);

            assertThatThrownBy(() -> onFake(rgw, store).createTenantResources(t).block()).hasMessageContaining("credentials check failed");
            assertThat(t.getMetadata().any()).containsEntry("datalake-blob-storage-access-id", "AKL")
                    .containsEntry("datalake-blob-storage-bucket", "lac-common");
            assertThat(rgw.adminCalls).isEmpty();
        }
    }

    @Test
    @DisplayName("lake of a type other than s3: left as is, no bucket")
    void aDataLakeOfAnotherTypeIsLeftAlone() {
        var store = new graal.systems.core.secrets.EncryptedMetadataTenantSecretStore(SALT);
        try (FakeTenantRgw rgw = new FakeTenantRgw()) {
            Tenant t = beforeTheLake(rgw, store);
            t.getMetadata().set("datalake-blob-storage-type", "abfs");

            Tenant after = onFake(rgw, store).createTenantResources(t).block();

            assertThat(after.getMetadata().any()).containsEntry("datalake-blob-storage-type", "abfs")
                    .doesNotContainKey("datalake-blob-storage-bucket");
            assertThat(rgw.buckets).doesNotContainKey("energie-demo-datalake");
        }
    }
}
