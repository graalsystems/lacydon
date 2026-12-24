package graal.systems.k8s;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.KubernetesTarget;
import io.fabric8.kubernetes.client.KubernetesClient;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/** The client cache: ONE client per target even under concurrency, and a replaced client is closed (2026-11-02). */
class ClientCacheAtomicityTest {

    private static class CountingFactory extends DefaultKubernetesClientFactory {
        final AtomicInteger built = new AtomicInteger();
        final List<KubernetesClient> clients = new java.util.concurrent.CopyOnWriteArrayList<>();

        @Override
        Mono<KubernetesClient> buildKubernetesClient(KubernetesTarget target) {
            return Mono.fromCallable(() -> {
                this.built.incrementAndGet();
                KubernetesClient client = mock(KubernetesClient.class);
                this.clients.add(client);
                return client;
            }).delaySubscription(Duration.ofMillis(200));
        }
    }

    private static KubernetesTarget target(boolean untrusted) {
        KubernetesTarget target = new KubernetesTarget();
        target.setMode("in-cluster");
        target.setUntrusted(untrusted);
        return target;
    }

    @Test
    @DisplayName("32 simultaneous first calls for the same target: ONE client built, the same for all (trusted and untrusted)")
    void concurrentFirstUsesBuildOneClient() {
        for (boolean untrusted : new boolean[]{false, true}) {
            CountingFactory factory = new CountingFactory();
            KubernetesTarget target = target(untrusted);
            List<Mono<KubernetesClient>> calls = new ArrayList<>();
            for (int i = 0; i < 32; i++) {
                calls.add(factory.getKubernetesClientFromCache(target).subscribeOn(Schedulers.boundedElastic()));
            }
            List<Object> got = Mono.zip(calls, a -> List.of(a)).block(Duration.ofSeconds(20));
            assertThat(factory.built).hasValue(1);
            assertThat(got).hasSize(32).containsOnly(factory.clients.get(0));
            assertThat(factory.getKubernetesClientFromCache(target).block()).isSameAs(factory.clients.get(0));
            assertThat(factory.built).hasValue(1);
            verify(factory.clients.get(0), never()).close();
        }
    }

    @Test
    @DisplayName("a client REPLACED in the trusted cache is closed (no more leak)")
    void replacedClientIsClosed() {
        CountingFactory factory = new CountingFactory();
        KubernetesTarget target = target(false);
        KubernetesClient old = mock(KubernetesClient.class);
        KubernetesClient replacement = mock(KubernetesClient.class);
        factory.cache.put(target, old);
        factory.cache.put(target, replacement);
        verify(old).close();
        verify(replacement, never()).close();
    }
}
