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
 * Lot L07 (F1.2): a GCP or generic bucket has no storage adapter. Listing it answers an explicit
 * 501 {@code feature_disabled} (rule 2 of CLAUDE.md), and no longer a configuration 400.
 * Azure has had its own since 2026-10-27: its bucket goes to the adapter that serves it, no longer to the 501.
 */
class BucketWithoutAdapterTest {

    @Test
    void aGcpOrGenericBucketAnswers501() throws Exception {
        BucketManager manager = manager(List.of());
        Tenant tenant = new Tenant();
        tenant.setId("energie-demo");

        assertThatThrownBy(() -> manager.getChildren(tenant, bucket(new GcpUri()), "/"))
                .isInstanceOf(FeatureDisabledException.class).hasMessageContaining("bucket.gcp");
        assertThatThrownBy(() -> manager.getChildren(tenant, bucket(new GenericUri()), "/"))
                .isInstanceOf(FeatureDisabledException.class).hasMessageContaining("bucket.generic");
    }

    @Test
    void anAzureBucketGoesToItsAdapter() throws Exception {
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
