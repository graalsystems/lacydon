package graal.systems.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.google.common.annotations.VisibleForTesting;
import graal.systems.core.KubernetesTarget;
import io.fabric8.kubernetes.client.KubernetesClient;
import lombok.AllArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;

import java.util.function.Function;

@Slf4j
@VisibleForTesting
@AllArgsConstructor
public class MockKubernetesClientFactory implements KubernetesClientFactory {

    private final KubernetesClient kubernetesClient;

    @Override
    public Mono<KubernetesClient> getKubernetesClientFromCache(KubernetesTarget target) {
        return Mono.just(this.kubernetesClient);
    }

    @Override
    public <T> Mono<T> usingKubeClientWhen(KubernetesTarget target, Function<KubernetesClient, Mono<T>> toExecute) {
        return Mono.usingWhen(
                getKubernetesClientFromCache(target),
                client -> toExecute.apply(client),
                client -> Mono.fromCallable(() -> {
                    log.debug(Thread.currentThread().getName() + " : Closing the client.");
                    client.close();
                    return 1;
                }));
    }

    @Override
    public <T> Mono<T> usingKubeClient(KubernetesTarget target, Function<KubernetesClient, T> toExecute) {
        return Mono.usingWhen(
                getKubernetesClientFromCache(target),
                client -> Mono.just(toExecute.apply(client)),
                client -> Mono.fromCallable(() -> {
                    log.debug(Thread.currentThread().getName() + " : Closing the client.");
                    client.close();
                    return 1;
                }));
    }
}
