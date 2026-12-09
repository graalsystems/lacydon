package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import io.fabric8.kubernetes.api.model.apps.StatefulSet;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.dsl.Resource;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.function.UnaryOperator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Le PATCH d'un StatefulSet est rejoué sur 409 (course avec le contrôleur ou un second start), jamais sur autre chose. */
class EditWithRetryTest {

    @SuppressWarnings("unchecked")
    private final Resource<StatefulSet> resource = mock(Resource.class);

    @Test
    @DisplayName("deux 409 puis succès : l'édition aboutit")
    void retriesOn409() {
        StatefulSet ok = new StatefulSet();
        when(this.resource.edit(any(UnaryOperator.class)))
                .thenThrow(new KubernetesClientException("modified", 409, null))
                .thenThrow(new KubernetesClientException("modified", 409, null))
                .thenReturn(ok);
        assertThat(KubernetesManagedDatabaseSchedulerAdapter.editWithRetry(this.resource, s -> s)).isSameAs(ok);
        verify(this.resource, times(3)).edit(any(UnaryOperator.class));
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("une autre erreur n'est pas rejouée ; un 409 permanent finit par remonter")
    void otherErrorsAndExhaustion() {
        when(this.resource.edit(any(UnaryOperator.class))).thenThrow(new KubernetesClientException("forbidden", 403, null));
        assertThatThrownBy(() -> KubernetesManagedDatabaseSchedulerAdapter.editWithRetry(this.resource, s -> s))
                .isInstanceOf(KubernetesClientException.class);
        verify(this.resource, times(1)).edit(any(UnaryOperator.class));

        Resource<StatefulSet> always = mock(Resource.class);
        when(always.edit(any(UnaryOperator.class))).thenThrow(new KubernetesClientException("modified", 409, null));
        assertThatThrownBy(() -> KubernetesManagedDatabaseSchedulerAdapter.editWithRetry(always, s -> s))
                .isInstanceOf(KubernetesClientException.class);
        verify(always, times(KubernetesManagedDatabaseSchedulerAdapter.EDIT_ATTEMPTS)).edit(any(UnaryOperator.class));
    }
}
