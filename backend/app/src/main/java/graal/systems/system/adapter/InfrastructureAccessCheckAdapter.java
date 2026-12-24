package graal.systems.system.adapter;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.KubernetesTarget;
import graal.systems.core.Tenant;
import graal.systems.system.InfrastructureCheck;
import reactor.core.publisher.Mono;

/**
 * Outbound port (2026-10-23): what a target's kubeconfig lets graal do in its execution
 * namespace. The domain ({@code InfrastructureManager}) calls it at creation, at a PATCH that changes
 * the kubeconfig, the context or the namespace, and for {@code POST /infrastructures/{id}/check}.
 *
 * <p>Implemented by the Kubernetes scheduler ({@code scheduler.k8s}); module switched off: 501 by
 * {@code DisabledModulePorts}.</p>
 */
public interface InfrastructureAccessCheckAdapter {

    /**
     * Queries the target's apiserver with a new client. Reachable: the result, {@code ready}
     * included. Unreachable, credentials refused, unusable kubeconfig: error
     * {@code KUBECONFIG_UNREACHABLE} (400), whose message never quotes the kubeconfig.
     */
    Mono<InfrastructureCheck> check(Tenant tenant, KubernetesTarget target);
}
