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
import graal.systems.core.Secret;
import graal.systems.core.Tenant;
import graal.systems.system.Bucket;
import graal.systems.system.Infrastructure;
import graal.systems.system.ManagedS3Uri;
import graal.systems.system.adapter.InfrastructureRepositoryAdapter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.DisplayName;
import org.mockito.Mockito;
import reactor.core.publisher.Mono;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Prod, 2026-10-30 (trace db22a7d40c623f6717e1876056d40770) : {@code MinioManagedBucketInfrastructureAdapter.java:52},
 * NPE sur {@code getMetadata().any()} d'une infrastructure sans métadonnées → 500. Désormais 400 nommé à la
 * création ; à la suppression, rien à vider (le bucket n'a jamais pu y être créé) et la ligne peut partir.
 */
class MinioManagedBucketInfrastructureAdapterTest {

    private final Tenant tenant = new Tenant();
    private final InfrastructureRepositoryAdapter infrastructures = Mockito.mock(InfrastructureRepositoryAdapter.class);
    private final MinioManagedBucketInfrastructureAdapter adapter = new MinioManagedBucketInfrastructureAdapter(this.infrastructures);

    private Bucket bucket(String infrastructureId) {
        this.tenant.setId("graal-admin");
        ManagedS3Uri uri = new ManagedS3Uri();
        uri.setPath("s3://b1");
        uri.setInfrastructureId(infrastructureId);
        Bucket bucket = new Bucket();
        bucket.setId("b1");
        bucket.setUri(uri);
        Infrastructure infrastructure = new Infrastructure();
        infrastructure.setId("infra-1");
        Mockito.when(this.infrastructures.findInfrastructureById(this.tenant, "infra-1")).thenReturn(Mono.just(infrastructure));
        Mockito.when(this.infrastructures.findInfrastructureById(this.tenant, "inconnue")).thenReturn(Mono.empty());
        return bucket;
    }

    @Test
    @DisplayName("création sur une infrastructure sans métadonnées : INFRASTRUCTURE_CONFIGURATION_ERROR, pas un NullPointerException")
    void createWithoutMetadataIsNamed() {
        assertThatThrownBy(() -> this.adapter.createManagedBucket(this.tenant, bucket("infra-1"), new Secret(), new Secret()).block())
                .isInstanceOfSatisfying(InternalException.class, e -> {
                    assertThat(e.getError().getCode()).isEqualTo("INFRASTRUCTURE_CONFIGURATION_ERROR");
                    assertThat(e.getError().getMessage()).contains("custom-blob-storage-endpoint-internal");
                });
    }

    @Test
    @DisplayName("création sans infrastructure, ou sur une inconnue : erreurs nommées, jamais un Mono vide")
    void createWithoutInfrastructureIsNamed() {
        assertThatThrownBy(() -> this.adapter.createManagedBucket(this.tenant, bucket(null), new Secret(), new Secret()).block())
                .isInstanceOfSatisfying(InternalException.class, e -> assertThat(e.getError().getMessage()).contains("infrastructure_id"));
        assertThatThrownBy(() -> this.adapter.createManagedBucket(this.tenant, bucket("inconnue"), new Secret(), new Secret()).block())
                .isInstanceOfSatisfying(InternalException.class, e -> assertThat(e.getError().getCode()).isEqualTo("INFRASTRUCTURE_NOT_FOUND"));
    }

    @Test
    @DisplayName("suppression sur une infrastructure sans métadonnées : rien à vider, la suppression aboutit")
    void deleteWithoutMetadataCompletes() {
        this.adapter.deleteManagedBucket(this.tenant, bucket("infra-1")).block();
    }
}
