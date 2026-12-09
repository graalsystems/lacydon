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
     * Comme {@link #usingKubeClient}, mais avec un client neuf, hors cache, fermé après usage : pour
     * vérifier une cible pas encore enregistrée. Par défaut (fabriques de test) : {@link #usingKubeClient}.
     */
    default <T> Mono<T> usingFreshKubeClient(KubernetesTarget target, Function<KubernetesClient, T> toExecute) {
        return usingKubeClient(target, toExecute);
    }

    /**
     * La cible est-elle sur le cluster de graal-api ({@link PlatformCluster}) ? Par défaut (fabriques de test, graal-api
     * hors d'un pod) : oui, comme avant.
     */
    default boolean isPlatformCluster(KubernetesTarget target) {
        return true;
    }
}
