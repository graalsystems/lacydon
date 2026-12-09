// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.domain;

import graal.systems.core.FeatureDisabledException;
import graal.systems.core.Tenant;
import graal.systems.system.AzureUri;
import graal.systems.system.Bucket;
import graal.systems.system.GcpUri;
import graal.systems.system.GenericUri;
import graal.systems.system.Uri;
import graal.systems.system.adapter.BucketStorageAdapter;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import reactor.core.publisher.Flux;

import java.lang.reflect.Constructor;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Lot L07 (F1.2) : un bucket GCP ou générique n'a pas d'adaptateur de stockage. Le lister répond
 * 501 {@code feature_disabled} nommé (règle 2 du CLAUDE.md), et non plus un 400 de configuration.
 * Azure a le sien depuis le 2026-10-27 : son bucket va à l'adaptateur qui le sert, plus au 501.
 */
class BucketWithoutAdapterTest {

    @Test
    void unBucketGcpOuGeneriqueRepond501() throws Exception {
        BucketManager manager = manager(List.of());
        Tenant tenant = new Tenant();
        tenant.setId("energie-demo");

        assertThatThrownBy(() -> manager.getChildren(tenant, bucket(new GcpUri()), "/"))
                .isInstanceOf(FeatureDisabledException.class).hasMessageContaining("bucket.gcp");
        assertThatThrownBy(() -> manager.getChildren(tenant, bucket(new GenericUri()), "/"))
                .isInstanceOf(FeatureDisabledException.class).hasMessageContaining("bucket.generic");
    }

    @Test
    void unBucketAzureVaASonAdaptateur() throws Exception {
        BucketStorageAdapter azure = Mockito.mock(BucketStorageAdapter.class);
        Mockito.when(azure.isSupported(Mockito.any(), Mockito.argThat(b -> b.getUri() instanceof AzureUri))).thenReturn(true);
        Mockito.when(azure.getChildren(Mockito.any(), Mockito.any(), Mockito.any())).thenReturn(Flux.empty());
        BucketManager manager = manager(List.of(azure));
        Tenant tenant = new Tenant();
        tenant.setId("energie-demo");

        assertThat(manager.getChildren(tenant, bucket(new AzureUri()), "/").collectList().block()).isEmpty();
        Mockito.verify(azure).getChildren(Mockito.eq(tenant), Mockito.any(), Mockito.eq("/"));
        assertThatThrownBy(() -> manager.getChildren(tenant, bucket(new GcpUri()), "/"))
                .isInstanceOf(FeatureDisabledException.class).hasMessageContaining("bucket.gcp");
    }

    private static BucketManager manager(List<BucketStorageAdapter> adapters) throws Exception {
        Constructor<?> constructor = BucketManager.class.getDeclaredConstructors()[0];
        Object[] arguments = new Object[constructor.getParameterCount()];
        for (int i = 0; i < arguments.length; i++) {
            Class<?> type = constructor.getParameterTypes()[i];
            arguments[i] = List.class.equals(type) ? adapters : Mockito.mock(type);
        }
        return (BucketManager) constructor.newInstance(arguments);
    }

    private static Bucket bucket(Uri uri) {
        Bucket bucket = new Bucket();
        bucket.setId("bucket-id");
        bucket.setUri(uri);
        return bucket;
    }
}
