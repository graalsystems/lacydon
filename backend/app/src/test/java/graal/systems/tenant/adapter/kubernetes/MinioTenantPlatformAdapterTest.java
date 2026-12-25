// SPDX-License-Identifier: Apache-2.0
package graal.systems.tenant.adapter.kubernetes;

import graal.systems.common.config.PlatformDefaultConfig;
import graal.systems.core.InternalException;
import graal.systems.core.secrets.EncryptedMetadataTenantSecretStore;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * What can be proven without MinIO: the SeaweedFS fallback only triggers on an error response, and the absent
 * endpoint is named.
 */
class MinioTenantPlatformAdapterTest {

    /** The platform defaults of the three storages (graal-defaults.yml), on a single endpoint. */
    static final Map<String, String> PLATFORM = Map.of(
            "libraries-blob-storage-endpoint-internal", "http://s3",
            "projects-blob-storage-endpoint-internal", "http://s3",
            "datalake-blob-storage-endpoint-internal", "http://s3",
            "datalake-blob-storage-endpoint", "http://s3",
            "datalake-blob-storage-region", "us-east-1",
            "datalake-blob-storage-path-style-access", "true",
            "datalake-blob-storage-ssl", "false");

    @Test
    void only_an_error_response_of_the_admin_api_triggers_the_fallback() {
        assertThat(MinioTenantPlatformAdapter.looksLikeMissingAdminApi(
                new RuntimeException("Request failed with response: <Error><Code>NoSuchBucket</Code></Error>"))).isTrue();
        assertThat(MinioTenantPlatformAdapter.looksLikeMissingAdminApi(new RuntimeException("Connection refused"))).isFalse();
        assertThat(MinioTenantPlatformAdapter.looksLikeMissingAdminApi(new RuntimeException((String) null))).isFalse();
    }

    @Test
    void a_missing_endpoint_is_a_named_configuration_error() {
        PlatformDefaultConfig config = new PlatformDefaultConfig();
        config.setMetadatas(Map.of("libraries-blob-storage-endpoint-internal", "http://seaweedfs:8333"));
        var adapter = new MinioTenantPlatformAdapter(new EncryptedMetadataTenantSecretStore("0123456789abcdef0123456789abcdef"), config);

        assertThat(adapter.endpointFor("libraries")).isEqualTo("http://seaweedfs:8333");
        assertThatThrownBy(() -> adapter.endpointFor("projects"))
                .isInstanceOf(InternalException.class)
                .hasMessageContaining("TENANT_CONFIGURATION_ERROR");
    }

    @Test
    void the_policy_is_bounded_to_the_bucket() {
        String policy = MinioTenantPlatformAdapter.bucketPolicy("energie-demo-projects");
        assertThat(policy).contains("arn:aws:s3:::energie-demo-projects\"").contains("arn:aws:s3:::energie-demo-projects/*").doesNotContain("__REPLACE__");
    }

    @Test
    void reprovision_keeps_working_keys_and_creates_only_the_missing_ones() throws Exception {
        PlatformDefaultConfig config = new PlatformDefaultConfig();
        config.setMetadatas(PLATFORM);
        io.minio.MinioClient client = org.mockito.Mockito.mock(io.minio.MinioClient.class);
        org.mockito.Mockito.when(client.bucketExists(org.mockito.ArgumentMatchers.any())).thenReturn(true);
        java.util.List<String> created = new java.util.ArrayList<>();
        var adapter = new MinioTenantPlatformAdapter(new EncryptedMetadataTenantSecretStore("0123456789abcdef0123456789abcdef"), config) {
            @Override
            io.minio.MinioClient minioClient(String endpoint) {
                return client;
            }

            @Override
            boolean credentialsWork(String endpoint, String bucket, String accessKey, String secretKey) {
                return "AK-IN-PLACE".equals(accessKey);
            }

            @Override
            Credentials perTenantCredentials(graal.systems.core.Tenant tenant, String endpoint, String bucket) {
                created.add(bucket);
                return new Credentials("AK-NEW", "SK-NEW", true);
            }
        };
        graal.systems.core.Tenant tenant = new graal.systems.core.Tenant();
        tenant.setId("energie-demo");
        tenant.setMetadata(new graal.systems.core.Metadata());
        tenant.getMetadata().set("libraries-blob-storage-access-id", "AK-IN-PLACE");
        tenant.getMetadata().set("libraries-blob-storage-access-secret", "SK-IN-PLACE");

        adapter.createTenantResources(tenant).block();

        // the "libraries" keys work: neither recreated nor rewritten (a run in progress holds them)
        assertThat(created).containsExactly("energie-demo-projects", "energie-demo-datalake");
        assertThat(tenant.getMetadata().any().get("libraries-blob-storage-access-secret")).isEqualTo("SK-IN-PLACE");
        assertThat(tenant.getMetadata().any().get("libraries-blob-storage-bucket")).isEqualTo("energie-demo-libraries");
        // the "projects" ones were missing: created and sealed
        assertThat(tenant.getMetadata().any().get("projects-blob-storage-access-secret").toString()).startsWith("enc:v2:");
    }

    /**
     * A stateful fake MinIO (2026-10-04, reported by graal-20 on a real MinIO): the administration keeps
     * each user's secret, and a signed client only sees the bucket if its secret is the right one.
     * The second call creates NEITHER user NOR secret, whether the keys arrive sealed (object already
     * provisioned) or open (reread by the registry).
     */
    static final class FakeMinio {
        final java.util.Map<String, String> users = new java.util.HashMap<>();
        int addUser;
        final io.minio.admin.MinioAdminClient admin = org.mockito.Mockito.mock(io.minio.admin.MinioAdminClient.class);
        final io.minio.MinioClient platform = org.mockito.Mockito.mock(io.minio.MinioClient.class);

        FakeMinio() throws Exception {
            org.mockito.Mockito.when(this.admin.listUsers()).thenReturn(java.util.Map.of());
            org.mockito.Mockito.doAnswer(call -> {
                this.addUser++;
                this.users.put(call.getArgument(0), call.getArgument(2));
                return null;
            }).when(this.admin).addUser(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.any(),
                    org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
            org.mockito.Mockito.when(this.platform.bucketExists(org.mockito.ArgumentMatchers.any())).thenReturn(true);
        }

        io.minio.MinioClient asTenant(String access, String secret) throws Exception {
            io.minio.MinioClient client = org.mockito.Mockito.mock(io.minio.MinioClient.class);
            org.mockito.Mockito.when(client.bucketExists(org.mockito.ArgumentMatchers.any())).thenReturn(secret.equals(this.users.get(access)));
            return client;
        }

        MinioTenantPlatformAdapter adapter(EncryptedMetadataTenantSecretStore store) {
            PlatformDefaultConfig config = new PlatformDefaultConfig();
            config.setMetadatas(PLATFORM);
            FakeMinio fake = this;
            return new MinioTenantPlatformAdapter(store, config) {
                @Override
                io.minio.MinioClient minioClient(String endpoint) {
                    return fake.platform;
                }

                @Override
                io.minio.admin.MinioAdminClient adminClient(String endpoint) {
                    return fake.admin;
                }

                @Override
                io.minio.MinioClient tenantClient(String endpoint, String accessKey, String secretKey) {
                    try {
                        return fake.asTenant(accessKey, secretKey);
                    } catch (Exception e) {
                        throw new IllegalStateException(e);
                    }
                }
            };
        }
    }

    @Test
    void the_second_call_rewrites_no_user() throws Exception {
        EncryptedMetadataTenantSecretStore store = new EncryptedMetadataTenantSecretStore("0123456789abcdef0123456789abcdef");
        FakeMinio minio = new FakeMinio();
        MinioTenantPlatformAdapter adapter = minio.adapter(store);
        graal.systems.core.Tenant tenant = new graal.systems.core.Tenant();
        tenant.setId("energie-demo");
        tenant.setMetadata(new graal.systems.core.Metadata());

        adapter.createTenantResources(tenant).block();
        assertThat(minio.addUser).as("first call: one user per bucket, lake included").isEqualTo(3);
        java.util.Map<String, String> secrets = new java.util.HashMap<>(minio.users);

        // second call on the object as is: its keys are SEALED
        adapter.createTenantResources(tenant).block();
        assertThat(minio.addUser).as("second call, sealed keys").isEqualTo(3);

        // third one, like the reprovisioning: reread by the registry, OPEN keys
        graal.systems.core.Tenant reread = new graal.systems.core.Tenant();
        reread.setId("energie-demo");
        reread.setMetadata(new graal.systems.core.Metadata());
        tenant.getMetadata().any().forEach((k, v) -> reread.getMetadata().set(k,
                v instanceof String text && store.isSealed(text) ? store.open(tenant, k, text) : v));
        adapter.createTenantResources(reread).block();
        assertThat(minio.addUser).as("third call, open keys").isEqualTo(3);
        assertThat(minio.users).as("no secret changed").isEqualTo(secrets);
    }

    @Test
    void refused_keys_are_recreated_but_an_outage_rewrites_nothing() throws Exception {
        EncryptedMetadataTenantSecretStore store = new EncryptedMetadataTenantSecretStore("0123456789abcdef0123456789abcdef");
        FakeMinio minio = new FakeMinio();
        graal.systems.core.Tenant tenant = new graal.systems.core.Tenant();
        tenant.setId("energie-demo");
        tenant.setMetadata(new graal.systems.core.Metadata());
        tenant.getMetadata().set("libraries-blob-storage-access-id", "unknown");
        tenant.getMetadata().set("libraries-blob-storage-access-secret", "faux");
        tenant.getMetadata().set("projects-blob-storage-access-id", "unknown");
        tenant.getMetadata().set("projects-blob-storage-access-secret", "faux");

        minio.adapter(store).createTenantResources(tenant).block();
        assertThat(minio.addUser).as("refused: recreated (and the lake, absent, created)").isEqualTo(3);

        // network failure during the check: failure, and NO rewrite
        FakeMinio down = new FakeMinio();
        MinioTenantPlatformAdapter adapter = new MinioTenantPlatformAdapter(store, configFor()) {
            @Override
            io.minio.MinioClient minioClient(String endpoint) {
                return down.platform;
            }

            @Override
            io.minio.admin.MinioAdminClient adminClient(String endpoint) {
                return down.admin;
            }

            @Override
            io.minio.MinioClient tenantClient(String endpoint, String accessKey, String secretKey) {
                io.minio.MinioClient client = org.mockito.Mockito.mock(io.minio.MinioClient.class);
                try {
                    org.mockito.Mockito.when(client.bucketExists(org.mockito.ArgumentMatchers.any())).thenThrow(new java.io.IOException("connection refused"));
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
                return client;
            }
        };
        assertThatThrownBy(() -> adapter.createTenantResources(tenant).block()).hasMessageContaining("credentials check failed");
        assertThat(down.addUser).as("failure: nothing rewritten").isZero();
    }

    @Test
    void a_bucket_that_is_not_empty_keeps_neither_the_users_nor_the_other_buckets() throws Exception {
        FakeMinio minio = new FakeMinio();
        List<String> removed = new java.util.ArrayList<>();
        org.mockito.Mockito.doAnswer(call -> {
            String bucket = call.<io.minio.RemoveBucketArgs>getArgument(0).bucket();
            if (bucket.endsWith("-libraries")) {
                throw new java.io.IOException("the bucket is not empty");
            }
            removed.add(bucket);
            return null;
        }).when(minio.platform).removeBucket(org.mockito.ArgumentMatchers.any());
        graal.systems.core.Tenant tenant = new graal.systems.core.Tenant();
        tenant.setId("energie-demo");

        assertThatThrownBy(() -> minio.adapter(new EncryptedMetadataTenantSecretStore("0123456789abcdef0123456789abcdef"))
                .deleteTenantResources(tenant).block())
                .as("what remains is said, with its name").hasMessageContaining("energie-demo-libraries")
                .hasMessageNotContaining("energie-demo-projects");

        assertThat(removed).containsExactly("energie-demo-projects", "energie-demo-datalake");
        for (String bucket : List.of("energie-demo-libraries", "energie-demo-projects", "energie-demo-datalake")) {
            org.mockito.Mockito.verify(minio.admin).deleteUser(bucket);
            org.mockito.Mockito.verify(minio.admin).removeCannedPolicy(bucket + "-policy");
        }
    }

    private static PlatformDefaultConfig configFor() {
        PlatformDefaultConfig config = new PlatformDefaultConfig();
        config.setMetadatas(PLATFORM);
        return config;
    }

    // ── The data lake (2026-10-30) ─────────────────────────────────────────────────────────────

    /** A tenant from before the lake: two MinIO users in place, their keys reread by the registry. */
    private static graal.systems.core.Tenant beforeTheLake(FakeMinio minio) {
        graal.systems.core.Tenant tenant = new graal.systems.core.Tenant();
        tenant.setId("energie-demo");
        tenant.setMetadata(new graal.systems.core.Metadata());
        for (String prefix : java.util.List.of("libraries", "projects")) {
            minio.users.put("energie-demo-" + prefix, "SECRET-" + prefix);
            tenant.getMetadata().set(prefix + "-blob-storage-access-id", "energie-demo-" + prefix);
            tenant.getMetadata().set(prefix + "-blob-storage-access-secret", "SECRET-" + prefix);
            tenant.getMetadata().set(prefix + "-blob-storage-bucket", "energie-demo-" + prefix);
        }
        return tenant;
    }

    @Test
    void reprovision_adds_the_lake_without_touching_existing_keys_then_touches_nothing_more() throws Exception {
        EncryptedMetadataTenantSecretStore store = new EncryptedMetadataTenantSecretStore("0123456789abcdef0123456789abcdef");
        FakeMinio minio = new FakeMinio();
        MinioTenantPlatformAdapter adapter = minio.adapter(store);
        graal.systems.core.Tenant tenant = beforeTheLake(minio);
        java.util.Map<String, String> secretsBefore = new java.util.HashMap<>(minio.users);

        adapter.createTenantResources(tenant).block();

        assertThat(minio.addUser).as("a single user created: the lake's").isEqualTo(1);
        assertThat(minio.users).containsAllEntriesOf(secretsBefore).containsKey("energie-demo-datalake");
        assertThat(tenant.getMetadata().any())
                .containsEntry("libraries-blob-storage-access-secret", "SECRET-libraries")
                .containsEntry("datalake-blob-storage-bucket", "energie-demo-datalake")
                .containsEntry("datalake-blob-storage-type", "s3")
                .containsEntry("datalake-blob-storage-endpoint-internal", "http://s3")
                .containsEntry("datalake-blob-storage-region", "us-east-1");
        assertThat(tenant.getMetadata().any().get("datalake-blob-storage-access-secret").toString()).startsWith("enc:v2:");
        assertThat(graal.systems.core.TenantStorage.missing(tenant.getMetadata(), "datalake")).isNull();
        org.mockito.Mockito.verify(minio.admin).addCannedPolicy(org.mockito.ArgumentMatchers.eq("energie-demo-datalake-policy"),
                org.mockito.ArgumentMatchers.contains("arn:aws:s3:::energie-demo-datalake/*"));

        java.util.Map<String, String> secretsAfter = new java.util.HashMap<>(minio.users);
        java.util.Map<String, Object> metadataAfter = new java.util.HashMap<>(tenant.getMetadata().any());
        adapter.createTenantResources(tenant).block();
        assertThat(minio.addUser).as("second call: nothing").isEqualTo(1);
        assertThat(minio.users).isEqualTo(secretsAfter);
        assertThat(tenant.getMetadata().any()).isEqualTo(metadataAfter);
    }

    @Test
    void a_working_hand_made_lake_is_kept_as_is() throws Exception {
        EncryptedMetadataTenantSecretStore store = new EncryptedMetadataTenantSecretStore("0123456789abcdef0123456789abcdef");
        FakeMinio minio = new FakeMinio();
        graal.systems.core.Tenant tenant = beforeTheLake(minio);
        minio.users.put("lac-share", "SECRET-lac");
        java.util.Map<String, String> handSet = Map.of("datalake-blob-storage-type", "s3",
                "datalake-blob-storage-bucket", "lac-common",
                "datalake-blob-storage-access-id", "lac-share", "datalake-blob-storage-access-secret", "SECRET-lac",
                "datalake-blob-storage-region", "eu-west-1", "datalake-blob-storage-endpoint-internal", "http://other-s3");
        handSet.forEach(tenant.getMetadata()::set);

        minio.adapter(store).createTenantResources(tenant).block();

        handSet.forEach((k, v) -> assertThat(tenant.getMetadata().any()).containsEntry(k, v));
        assertThat(minio.addUser).isZero();
        org.mockito.Mockito.verify(minio.platform, org.mockito.Mockito.never()).makeBucket(org.mockito.ArgumentMatchers.any());
    }
}
