package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.AuthenticationType;
import graal.systems.core.InternalAuthentication;
import graal.systems.core.InternalException;
import graal.systems.core.Secret;
import graal.systems.core.Tenant;
import graal.systems.core.User;
import graal.systems.core.date.InstantFactory;
import graal.systems.system.AzureUri;
import graal.systems.system.Bucket;
import graal.systems.system.GcpUri;
import graal.systems.system.adapter.BucketRepositoryAdapter;
import graal.systems.system.adapter.SearchOperationAdapter;
import graal.systems.system.port.QuotaManagerInputPort;
import graal.systems.system.port.SecretManagerInputPort;
import graal.systems.security.rbac.RbacService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import reactor.core.publisher.Mono;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Declaring an Azure bucket (2026-10-27, feat/buckets-azure): everything is checked BEFORE the first secret is
 * written (before: an absent client_id raised a NullPointerException, 500), the account key goes into the
 * tenant's vault, and the secret ids of an Azure or GCP bucket are not rewritten.
 */
class BucketManagerAzureTest {

    private static final String KEY = Base64.getEncoder().encodeToString("dummy-account-key-64-bytes-.-dummy-account-key-64-bytes-.-.".getBytes(StandardCharsets.UTF_8));
    private static final String PATH = "https://accountproof.blob.core.windows.net/graal-proof";

    private final Tenant tenant = new Tenant();
    private BucketManager manager;
    private SecretManagerInputPort secrets;
    private BucketRepositoryAdapter repository;

    @BeforeEach
    void before() throws Exception {
        this.tenant.setId("energie-demo");
        Constructor<?> constructor = BucketManager.class.getDeclaredConstructors()[0];
        Object[] arguments = new Object[constructor.getParameterCount()];
        for (int i = 0; i < arguments.length; i++) {
            Class<?> type = constructor.getParameterTypes()[i];
            arguments[i] = List.class.equals(type) ? List.of() : Mockito.mock(type);
        }
        this.manager = (BucketManager) constructor.newInstance(arguments);
        this.secrets = find(arguments, SecretManagerInputPort.class);
        this.repository = find(arguments, BucketRepositoryAdapter.class);
        Mockito.when(find(arguments, InstantFactory.class).now()).thenReturn(Instant.parse("2026-10-27T10:00:00Z"));
        Mockito.when(this.secrets.createSecret(ArgumentMatchers.any(), ArgumentMatchers.any())).thenAnswer(a -> {
            Secret secret = a.getArgument(1);
            secret.setId("secret-" + secret.getName().hashCode());
            return Mono.just(secret);
        });
        Mockito.when(this.repository.createBucket(ArgumentMatchers.any(), ArgumentMatchers.any())).thenAnswer(a -> Mono.just(a.getArgument(1)));
        Mockito.when(this.repository.updateBucket(ArgumentMatchers.any(), ArgumentMatchers.any())).thenAnswer(a -> Mono.just(a.getArgument(1)));
        Mockito.when(find(arguments, SearchOperationAdapter.class).save(ArgumentMatchers.any(), ArgumentMatchers.any())).thenReturn(Mono.empty());
        Mockito.when(find(arguments, SearchOperationAdapter.class).update(ArgumentMatchers.any(), ArgumentMatchers.any())).thenReturn(Mono.empty());
        Mockito.when(find(arguments, QuotaManagerInputPort.class).incrementOrDecrementValueForQuota(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any())).thenReturn(Mono.just(1));
        RbacService rbac = find(arguments, RbacService.class);
        Mockito.when(rbac.doIfPermission(ArgumentMatchers.any(), ArgumentMatchers.anyString(), ArgumentMatchers.anyString(),
                ArgumentMatchers.anyString(), ArgumentMatchers.<Mono<Object>>any())).thenAnswer(a -> a.getArgument(4));
    }

    @Test
    @DisplayName("explicit refusals, without any secret written: incomplete principal, two authentications, path, tenant, unreadable key")
    void declarationIsCheckedBeforeAnySecret() {
        assertRefused(azure(PATH, null, null, null, null), "MISSING_PARAMETER", "uri.tenant_id");
        assertRefused(azure(PATH, "3b72b1c7-aea9-48a5-a5c3-4079d37a2456", null, "s", null), "MISSING_PARAMETER", "uri.client_id");
        assertRefused(azure(PATH, "t", "c", "s", KEY), "BUCKET_INVALID", "not both");
        assertRefused(azure("s3://graal-proof", null, null, null, KEY), "BUCKET_INVALID", "uri.path");
        assertRefused(azure(PATH + "/../other", null, null, null, KEY), "BUCKET_INVALID", "'..'");
        assertRefused(azure(PATH, "../common", "c", "s", null), "BUCKET_INVALID", "uri.tenant_id");
        assertRefused(azure(PATH, null, null, null, "not a key!"), "BUCKET_INVALID", "uri.account_key");
        Mockito.verify(this.secrets, Mockito.never()).createSecret(ArgumentMatchers.any(), ArgumentMatchers.any());
    }

    @Test
    @DisplayName("account key: ONE secret (base64 of the key, bucket label), the declaration only keeps its identifier")
    void accountKeyGoesToTheVault() throws Exception {
        Bucket bucket = azure(PATH, null, null, null, KEY);

        Bucket created = create(bucket);

        ArgumentCaptor<Secret> secret = ArgumentCaptor.forClass(Secret.class);
        Mockito.verify(this.secrets).createSecret(ArgumentMatchers.eq(this.tenant), secret.capture());
        assertThat(new String(Base64.getDecoder().decode(secret.getValue().getData()), StandardCharsets.UTF_8)).isEqualTo(KEY);
        assertThat(secret.getValue().getLabels()).containsEntry("bucket", created.getId());
        AzureUri uri = (AzureUri) created.getUri();
        assertThat(uri.getAccountKey()).isEqualTo(secret.getValue().getId()).isNotEqualTo(KEY);
        assertThat(uri.getClientSecret()).isNull();
    }

    @Test
    @DisplayName("service principal: client and secret in the vault, tenant kept in clear text (it is not secret)")
    void servicePrincipalGoesToTheVault() throws Exception {
        Bucket created = create(azure("abfss://graal-proof@accountproof.dfs.core.windows.net/base", " contoso.onmicrosoft.com ", "client", "client-secret", null));

        Mockito.verify(this.secrets, Mockito.times(2)).createSecret(ArgumentMatchers.eq(this.tenant), ArgumentMatchers.any());
        AzureUri uri = (AzureUri) created.getUri();
        assertThat(uri.getClientSecret()).startsWith("secret-").isNotEqualTo("client-secret");
        assertThat(uri.getTenantId()).isEqualTo("contoso.onmicrosoft.com");
    }

    @Test
    @DisplayName("PATCH: the secret identifiers of an Azure or GCP bucket do not change; the tenant does")
    void secretIdsAreImmutable() {
        Bucket before = azure(PATH, "t", "secret-a", "secret-b", null);
        assertThatThrownBy(() -> this.manager.updateBucket(this.tenant, before, azure(PATH, "t", "secret-a", "secret-of-another", null)).block())
                .isInstanceOf(InternalException.class).hasMessageContaining("BUCKET_IMMUTABLE");
        assertThatThrownBy(() -> this.manager.updateBucket(this.tenant, before, azure(PATH, "t", "secret-a", "secret-b", "secret-c")).block())
                .isInstanceOf(InternalException.class).hasMessageContaining("BUCKET_IMMUTABLE");
        Bucket otherTenant = azure(PATH, "other-tenant", "secret-a", "secret-b", null);
        assertThat(this.manager.updateBucket(this.tenant, before, otherTenant).block()).isSameAs(otherTenant);

        Bucket gcp = gcp("secret-sa");
        assertThatThrownBy(() -> this.manager.updateBucket(this.tenant, gcp, gcp("secret-other")).block())
                .isInstanceOf(InternalException.class).hasMessageContaining("BUCKET_IMMUTABLE");
        Mockito.verify(this.repository, Mockito.times(1)).updateBucket(ArgumentMatchers.any(), ArgumentMatchers.any());
    }

    private void assertRefused(Bucket bucket, String code, String naming) {
        assertThatThrownBy(() -> create(bucket)).as(code + " " + naming)
                .isInstanceOf(InternalException.class).hasMessageContaining(code).hasMessageContaining(naming);
    }

    private Bucket create(Bucket bucket) throws Exception {
        Method method = BucketManager.class.getDeclaredMethod("internalCreateBucket", Tenant.class, org.springframework.security.core.Authentication.class, Bucket.class);
        method.setAccessible(true);
        User user = new User();
        user.setId("claire");
        InternalAuthentication authentication = new InternalAuthentication("energie-demo", AuthenticationType.USER, user, "claire", List.of(), false, "127.0.0.1");
        @SuppressWarnings("unchecked")
        Mono<Bucket> result = (Mono<Bucket>) method.invoke(this.manager, this.tenant, authentication, bucket);
        return result.block();
    }

    private static Bucket azure(String path, String tenantId, String clientId, String clientSecret, String accountKey) {
        AzureUri uri = new AzureUri();
        uri.setPath(path);
        uri.setTenantId(tenantId);
        uri.setClientId(clientId);
        uri.setClientSecret(clientSecret);
        uri.setAccountKey(accountKey);
        Bucket bucket = new Bucket();
        bucket.setId("bucket-id");
        bucket.setName("measurements-azure");
        bucket.setUri(uri);
        bucket.setLabels(new HashMap<>());
        return bucket;
    }

    private static Bucket gcp(String credentials) {
        GcpUri uri = new GcpUri();
        uri.setPath("gs://measurements");
        uri.setServiceAccountCredentials(credentials);
        Bucket bucket = new Bucket();
        bucket.setId("bucket-gcp");
        bucket.setUri(uri);
        bucket.setLabels(new HashMap<>(Map.of()));
        return bucket;
    }

    private static <T> T find(Object[] arguments, Class<T> type) {
        for (Object argument : arguments) {
            if (type.isInstance(argument)) {
                return type.cast(argument);
            }
        }
        throw new IllegalStateException(type.getName());
    }
}
