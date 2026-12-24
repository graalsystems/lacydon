// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.domain;

import graal.systems.core.Secret;
import graal.systems.core.Tenant;
import graal.systems.security.rbac.RbacService;
import graal.systems.system.Bucket;
import graal.systems.system.S3Uri;
import graal.systems.system.adapter.BucketRepositoryAdapter;
import graal.systems.system.adapter.SearchOperationAdapter;
import graal.systems.system.port.QuotaManagerInputPort;
import graal.systems.system.port.SecretManagerInputPort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import reactor.core.publisher.Mono;

import java.lang.reflect.Constructor;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 2026-10-25 (dev): deleting a declared S3 bucket left its two key secrets (access, secret)
 * orphaned in the tenant's secrets. They now go with it, and a failure to delete a secret
 * does not restore the bucket.
 */
class BucketDeleteSecretsTest {

    private final Tenant tenant = new Tenant();
    private BucketManager manager;
    private BucketRepositoryAdapter repository;
    private SecretManagerInputPort secrets;

    @BeforeEach
    void before() throws Exception {
        this.tenant.setId("energie-demo");
        Constructor<?> constructor = BucketManager.class.getDeclaredConstructors()[0];
        Object[] arguments = new Object[constructor.getParameterCount()];
        for (int i = 0; i < arguments.length; i++) {
            arguments[i] = Mockito.mock(constructor.getParameterTypes()[i]);
        }
        this.manager = (BucketManager) constructor.newInstance(arguments);
        this.repository = find(arguments, BucketRepositoryAdapter.class);
        this.secrets = find(arguments, SecretManagerInputPort.class);
        RbacService rbac = find(arguments, RbacService.class);
        Mockito.when(rbac.doIfPermission(ArgumentMatchers.any(), ArgumentMatchers.anyString(), ArgumentMatchers.anyString(),
                ArgumentMatchers.anyString(), ArgumentMatchers.<Mono<Object>>any())).thenAnswer(a -> a.getArgument(4));
        Mockito.when(rbac.forgetResource(ArgumentMatchers.any(), ArgumentMatchers.anyString(), ArgumentMatchers.anyString())).thenReturn(Mono.just(0L));
        Mockito.when(this.repository.deleteBucket(ArgumentMatchers.any(), ArgumentMatchers.anyString())).thenReturn(Mono.empty());
        Mockito.when(find(arguments, SearchOperationAdapter.class).delete(ArgumentMatchers.any(Tenant.class), ArgumentMatchers.any())).thenReturn(Mono.empty());
        Mockito.when(find(arguments, QuotaManagerInputPort.class).incrementOrDecrementValueForQuota(ArgumentMatchers.any(), ArgumentMatchers.anyString(), ArgumentMatchers.anyInt()))
                .thenReturn(Mono.just(0));

        S3Uri uri = new S3Uri();
        uri.setPath("s3://measurements");
        uri.setAccessKey("secret-acces");
        uri.setSecretKey("secret-key");
        Bucket bucket = new Bucket();
        bucket.setId("b1");
        bucket.setUri(uri);
        Mockito.when(this.repository.findBucketByBucketId(this.tenant, "b1")).thenReturn(Mono.just(bucket));
    }

    @Test
    @DisplayName("deleting an S3 bucket deletes its two key secrets")
    void secretsGoWithTheBucket() {
        Mockito.when(this.secrets.deleteSecretById(ArgumentMatchers.eq(this.tenant), ArgumentMatchers.anyString())).thenReturn(Mono.just(new Secret()));

        assertThat(this.manager.deleteBucketById(this.tenant, "b1").block()).isNotNull();

        Mockito.verify(this.secrets).deleteSecretById(this.tenant, "secret-acces");
        Mockito.verify(this.secrets).deleteSecretById(this.tenant, "secret-key");
        Mockito.verify(this.repository).deleteBucket(this.tenant, "b1");
    }

    @Test
    @DisplayName("an already absent secret does not make the bucket deletion fail")
    void aMissingSecretDoesNotBlock() {
        Mockito.when(this.secrets.deleteSecretById(this.tenant, "secret-acces")).thenReturn(Mono.error(new IllegalStateException("absent")));
        Mockito.when(this.secrets.deleteSecretById(this.tenant, "secret-key")).thenReturn(Mono.just(new Secret()));

        assertThat(this.manager.deleteBucketById(this.tenant, "b1").block()).isNotNull();

        Mockito.verify(this.secrets).deleteSecretById(this.tenant, "secret-key");
    }

    @Test
    @DisplayName("Azure by account key (neither client nor secret): the deletion does not throw, the account key is removed")
    void azureAccountKeyOnly() {
        graal.systems.system.AzureUri uri = new graal.systems.system.AzureUri();
        uri.setPath("https://account.blob.core.windows.net/container");
        uri.setAccountKey("secret-key-account");
        Bucket bucket = new Bucket();
        bucket.setId("b2");
        bucket.setUri(uri);
        Mockito.when(this.repository.findBucketByBucketId(this.tenant, "b2")).thenReturn(Mono.just(bucket));
        Mockito.when(this.secrets.deleteSecretById(this.tenant, "secret-key-account")).thenReturn(Mono.just(new Secret()));

        assertThat(this.manager.deleteBucketById(this.tenant, "b2").block()).isNotNull();

        Mockito.verify(this.secrets).deleteSecretById(this.tenant, "secret-key-account");
        Mockito.verify(this.secrets, Mockito.times(1)).deleteSecretById(ArgumentMatchers.any(), ArgumentMatchers.anyString());
    }

    private static <T> T find(Object[] arguments, Class<T> type) {
        for (Object argument : arguments) {
            if (type.isInstance(argument)) {
                return type.cast(argument);
            }
        }
        throw new IllegalStateException(type.getSimpleName());
    }
}
