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

import graal.systems.core.KubernetesTarget;
import io.fabric8.kubernetes.client.KubernetesClient;
import reactor.core.publisher.Mono;

import java.util.function.Function;

public interface KubernetesClientFactory {

    <T> Mono<T> usingKubeClientWhen(KubernetesTarget target, Function<KubernetesClient, Mono<T>> toExecute);

    <T> Mono<T> usingKubeClient(KubernetesTarget target, Function<KubernetesClient, T> toExecute);

    Mono<KubernetesClient> getKubernetesClientFromCache(KubernetesTarget target);

    /**
     * Like {@link #usingKubeClient}, but with a new client, outside the cache, closed after use: to
     * check a target not yet registered. By default (test factories): {@link #usingKubeClient}.
     */
    default <T> Mono<T> usingFreshKubeClient(KubernetesTarget target, Function<KubernetesClient, T> toExecute) {
        return usingKubeClient(target, toExecute);
    }

    /**
     * Is the target on the graal-api cluster ({@link PlatformCluster})? By default (test factories, graal-api
     * outside a pod): yes, as before.
     */
    default boolean isPlatformCluster(KubernetesTarget target) {
        return true;
    }
}
