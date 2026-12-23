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
import graal.systems.system.adapter.ManagedBucketStorageDriver;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import reactor.core.publisher.Mono;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The routing of a managed bucket by {@code custom-blob-storage-type}: absent = MinIO (previous behavior). */
class ManagedBucketInfrastructureRouterTest {

    private final Tenant tenant = new Tenant();
    private final InfrastructureRepositoryAdapter infrastructures = Mockito.mock(InfrastructureRepositoryAdapter.class);
    private final ManagedBucketStorageDriver minio = Mockito.mock(ManagedBucketStorageDriver.class);
    private final ManagedBucketStorageDriver ceph = Mockito.mock(ManagedBucketStorageDriver.class);
    private ManagedBucketInfrastructureRouter router;
    private Infrastructure infrastructure;

    @BeforeEach
    void before() {
        this.tenant.setId("t1");
        when(this.minio.storageType()).thenReturn("minio");
        when(this.ceph.storageType()).thenReturn("ceph");
        when(this.minio.createManagedBucket(any(), any(), any(), any())).thenAnswer(i -> Mono.just(i.getArgument(1)));
        when(this.ceph.createManagedBucket(any(), any(), any(), any())).thenAnswer(i -> Mono.just(i.getArgument(1)));
        when(this.minio.deleteManagedBucket(any(), any())).thenReturn(Mono.empty());
        when(this.ceph.deleteManagedBucket(any(), any())).thenReturn(Mono.empty());
        this.router = new ManagedBucketInfrastructureRouter(this.infrastructures, List.of(this.minio, this.ceph));
        this.infrastructure = new Infrastructure();
        this.infrastructure.setId("infra-1");
        this.infrastructure.setMetadata(new Metadata());
        when(this.infrastructures.findInfrastructureById(this.tenant, "infra-1")).thenAnswer(i -> Mono.just(this.infrastructure));
    }

    private static Bucket bucket() {
        ManagedS3Uri uri = new ManagedS3Uri();
        uri.setPath("s3://b1");
        uri.setInfrastructureId("infra-1");
        Bucket bucket = new Bucket();
        bucket.setId("b1");
        bucket.setUri(uri);
        return bucket;
    }

    @Test
    @DisplayName("without custom-blob-storage-type: the MinIO driver, as before")
    void noTypeIsMinio() {
        this.router.createManagedBucket(this.tenant, bucket(), new Secret(), new Secret()).block();
        this.router.deleteManagedBucket(this.tenant, bucket()).block();

        verify(this.minio).createManagedBucket(any(), any(), any(), any());
        verify(this.minio).deleteManagedBucket(any(), any());
        verify(this.ceph, never()).createManagedBucket(any(), any(), any(), any());
    }

    @Test
    @DisplayName("custom-blob-storage-type=Ceph (case and spaces tolerated): the RGW driver")
    void cephIsRgw() {
        this.infrastructure.getMetadata().set(ManagedBucketStorage.TYPE, " Ceph ");

        this.router.createManagedBucket(this.tenant, bucket(), new Secret(), new Secret()).block();
        this.router.deleteManagedBucket(this.tenant, bucket()).block();

        verify(this.ceph).createManagedBucket(any(), any(), any(), any());
        verify(this.ceph).deleteManagedBucket(any(), any());
        verify(this.minio, never()).createManagedBucket(any(), any(), any(), any());
    }

    @Test
    @DisplayName("unknown type: 400 INFRASTRUCTURE_CONFIGURATION_ERROR naming the key and the values; deletion succeeds")
    void anUnknownTypeIsNamed() {
        this.infrastructure.getMetadata().set(ManagedBucketStorage.TYPE, "seaweedfs");

        assertThatThrownBy(() -> this.router.createManagedBucket(this.tenant, bucket(), new Secret(), new Secret()).block())
                .isInstanceOfSatisfying(InternalException.class, e -> {
                    assertThat(e.getError().getCode()).isEqualTo("INFRASTRUCTURE_CONFIGURATION_ERROR");
                    assertThat(e.getError().getMessage()).contains("infra-1", ManagedBucketStorage.TYPE, "seaweedfs", "minio, ceph");
                });
        this.router.deleteManagedBucket(this.tenant, bucket()).block();
        verify(this.minio, never()).deleteManagedBucket(any(), any());
        verify(this.ceph, never()).deleteManagedBucket(any(), any());
    }

    @Test
    @DisplayName("without infrastructure_id or with an unknown one: explicit errors, never an empty Mono")
    void infrastructureIsNamed() {
        Bucket without = bucket();
        ((ManagedS3Uri) without.getUri()).setInfrastructureId(null);
        assertThatThrownBy(() -> this.router.createManagedBucket(this.tenant, without, new Secret(), new Secret()).block())
                .isInstanceOfSatisfying(InternalException.class, e -> assertThat(e.getError().getMessage()).contains("infrastructure_id"));

        Bucket unknown = bucket();
        ((ManagedS3Uri) unknown.getUri()).setInfrastructureId("unknown");
        when(this.infrastructures.findInfrastructureById(this.tenant, "unknown")).thenReturn(Mono.empty());
        assertThatThrownBy(() -> this.router.createManagedBucket(this.tenant, unknown, new Secret(), new Secret()).block())
                .isInstanceOfSatisfying(InternalException.class, e -> assertThat(e.getError().getCode()).isEqualTo("INFRASTRUCTURE_NOT_FOUND"));
    }
}
