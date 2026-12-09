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
import graal.systems.core.KubernetesTarget;
import graal.systems.core.Metadata;
import graal.systems.core.Secret;
import graal.systems.core.Tenant;
import graal.systems.core.User;
import graal.systems.security.rbac.RbacService;
import graal.systems.system.Bucket;
import graal.systems.system.Infrastructure;
import graal.systems.system.ManagedBucketStorage;
import graal.systems.system.ManagedS3Uri;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.adapter.BucketRepositoryAdapter;
import graal.systems.system.adapter.InfrastructureRepositoryAdapter;
import graal.systems.system.adapter.ManagedBucketInfrastructureAdapter;
import graal.systems.system.adapter.SearchOperationAdapter;
import graal.systems.system.port.QuotaManagerInputPort;
import graal.systems.system.port.SecretManagerInputPort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import reactor.core.publisher.Mono;
import reactor.util.function.Tuples;

import java.lang.reflect.Constructor;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Un bucket GÉRÉ (prod, 2026-10-30, trace db22a7d40c623f6717e1876056d40770) : une infrastructure sans métadonnées
 * de stockage rendait 500 APRÈS l'écriture du bucket et de ses secrets. Tout se vérifie désormais avant la
 * première écriture ; et un refus du stockage retire ce qui a été écrit.
 */
class BucketManagerManagedTest {

    private final Tenant tenant = new Tenant();
    private final Infrastructure infrastructure = new Infrastructure();
    private BucketManager manager;
    private BucketRepositoryAdapter repository;
    private SecretManagerInputPort secrets;
    private ManagedBucketInfrastructureAdapter storage;

    @BeforeEach
    void before() throws Exception {
        this.tenant.setId("graal-admin");
        this.infrastructure.setId("infra-1");
        this.infrastructure.setTarget(new KubernetesTarget());
        Constructor<?> constructor = BucketManager.class.getDeclaredConstructors()[0];
        Object[] arguments = new Object[constructor.getParameterCount()];
        for (int i = 0; i < arguments.length; i++) {
            arguments[i] = Mockito.mock(constructor.getParameterTypes()[i]);
        }
        this.manager = (BucketManager) constructor.newInstance(arguments);
        this.repository = find(arguments, BucketRepositoryAdapter.class);
        this.secrets = find(arguments, SecretManagerInputPort.class);
        this.storage = find(arguments, ManagedBucketInfrastructureAdapter.class);
        RbacService rbac = find(arguments, RbacService.class);
        Mockito.when(rbac.doIfAnyPermissions(ArgumentMatchers.any(), ArgumentMatchers.anyList(), ArgumentMatchers.<Mono<Object>>any()))
                .thenAnswer(a -> a.getArgument(2));
        Mockito.when(rbac.assignForCurrentUser(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any()))
                .thenReturn(Mono.empty());
        Mockito.when(find(arguments, QuotaManagerInputPort.class).canUpdateQuota(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any()))
                .thenReturn(Mono.just(Tuples.of(true, 0, 0, 100)));
        Mockito.when(find(arguments, InfrastructureRepositoryAdapter.class).findInfrastructureById(this.tenant, "infra-1"))
                .thenReturn(Mono.just(this.infrastructure));
        Mockito.when(find(arguments, InfrastructureRepositoryAdapter.class).findInfrastructureById(this.tenant, "inconnue"))
                .thenReturn(Mono.empty());
        Mockito.when(find(arguments, SearchOperationAdapter.class).save(ArgumentMatchers.any(Tenant.class), ArgumentMatchers.any())).thenReturn(Mono.empty());
        Mockito.when(this.secrets.createSecret(ArgumentMatchers.any(), ArgumentMatchers.any())).thenAnswer(a -> {
            Secret secret = a.getArgument(1);
            secret.setId("secret-" + UUID.randomUUID());
            return Mono.just(secret);
        });
        Mockito.when(this.secrets.deleteSecretById(ArgumentMatchers.any(), ArgumentMatchers.anyString())).thenReturn(Mono.just(new Secret()));
        Mockito.when(this.repository.createBucket(ArgumentMatchers.any(), ArgumentMatchers.any())).thenAnswer(a -> Mono.just(a.getArgument(1)));
        Mockito.when(this.repository.deleteBucket(ArgumentMatchers.any(), ArgumentMatchers.anyString())).thenReturn(Mono.empty());
    }

    private Mono<Bucket> create(String infrastructureId) {
        ManagedS3Uri uri = new ManagedS3Uri();
        uri.setPath("s3://mesures");
        uri.setInfrastructureId(infrastructureId);
        Bucket bucket = new Bucket();
        bucket.setName("mesures");
        bucket.setUri(uri);
        User alice = new User();
        alice.setId("usr-alice");
        InternalAuthentication user = new InternalAuthentication("graal-admin", AuthenticationType.USER, alice, null, List.of(), false, null);
        return this.manager.createBucket(this.tenant, bucket).contextWrite(ReactiveSecurityContextHolder.withAuthentication(user));
    }

    private void nothingWritten() {
        Mockito.verify(this.secrets, Mockito.never()).createSecret(ArgumentMatchers.any(), ArgumentMatchers.any());
        Mockito.verify(this.repository, Mockito.never()).createBucket(ArgumentMatchers.any(), ArgumentMatchers.any());
        Mockito.verifyNoInteractions(this.storage);
    }

    @Test
    @DisplayName("infrastructure sans métadonnées : 400 INFRASTRUCTURE_CONFIGURATION_ERROR qui nomme les clés absentes, rien d'écrit")
    void noMetadataIsNamedBeforeAnyWrite() {
        this.infrastructure.setMetadata(null);

        assertThatThrownBy(() -> create("infra-1").block())
                .isInstanceOfSatisfying(InternalException.class, e -> {
                    assertThat(e.getError().getCode()).isEqualTo("INFRASTRUCTURE_CONFIGURATION_ERROR");
                    assertThat(e.getError().getMessage()).contains("infra-1").contains(ManagedBucketStorage.ENDPOINT)
                            .contains(ManagedBucketStorage.ACCESS_ID).contains(ManagedBucketStorage.ACCESS_SECRET);
                });
        nothingWritten();
    }

    @Test
    @DisplayName("métadonnées partielles : seule la clé absente est nommée, jamais une valeur")
    void onlyTheMissingKeyIsNamed() {
        Metadata metadata = new Metadata();
        metadata.set(ManagedBucketStorage.ENDPOINT, "http://rgw:7480");
        metadata.set(ManagedBucketStorage.ACCESS_ID, "admin");
        this.infrastructure.setMetadata(metadata);

        assertThatThrownBy(() -> create("infra-1").block())
                .isInstanceOfSatisfying(InternalException.class, e -> assertThat(e.getError().getMessage())
                        .contains(ManagedBucketStorage.ACCESS_SECRET).doesNotContain(ManagedBucketStorage.ACCESS_ID + ",").doesNotContain("rgw"));
        nothingWritten();
    }

    @Test
    @DisplayName("sans infrastructure_id : MISSING_PARAMETER nomme infrastructure_id (plus « id ») ; inconnue : INFRASTRUCTURE_NOT_FOUND")
    void theInfrastructureIdIsNamed() {
        assertThatThrownBy(() -> create(null).block())
                .isInstanceOfSatisfying(InternalException.class, e -> {
                    assertThat(e.getError().getCode()).isEqualTo("MISSING_PARAMETER");
                    assertThat(e.getError().getMessage()).contains("infrastructure_id");
                });
        assertThatThrownBy(() -> create("inconnue").block())
                .isInstanceOfSatisfying(InternalException.class, e -> assertThat(e.getError().getCode()).isEqualTo("INFRASTRUCTURE_NOT_FOUND"));
        nothingWritten();
    }

    @Test
    @DisplayName("le stockage refuse : l'erreur nommée est rendue, la ligne du bucket et ses deux secrets sont retirés")
    void aStorageRefusalLeavesNothing() {
        Metadata metadata = new Metadata();
        metadata.set(ManagedBucketStorage.ENDPOINT, "http://rgw:7480");
        metadata.set(ManagedBucketStorage.ACCESS_ID, "admin");
        metadata.set(ManagedBucketStorage.ACCESS_SECRET, "secret-admin");
        this.infrastructure.setMetadata(metadata);
        Mockito.when(this.storage.createManagedBucket(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any()))
                .thenReturn(Mono.error(StandardErrorCodes.BUCKET_STORAGE_REFUSED.wrapAsException("AccessDenied on bucket mesures")));

        assertThatThrownBy(() -> create("infra-1").block())
                .isInstanceOfSatisfying(InternalException.class, e -> assertThat(e.getError().getCode()).isEqualTo("BUCKET_STORAGE_REFUSED"));
        Mockito.verify(this.repository).deleteBucket(ArgumentMatchers.eq(this.tenant), ArgumentMatchers.anyString());
        Mockito.verify(this.secrets, Mockito.times(2)).deleteSecretById(ArgumentMatchers.eq(this.tenant), ArgumentMatchers.startsWith("secret-"));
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
