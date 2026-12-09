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
 * Port sortant (2026-10-23) : ce que le kubeconfig d'une cible permet à graal dans son namespace
 * d'exécution. Le domaine ({@code InfrastructureManager}) l'appelle à la création, au PATCH qui change
 * le kubeconfig, le contexte ou le namespace, et pour {@code POST /infrastructures/{id}/check}.
 *
 * <p>Implémenté par l'ordonnanceur Kubernetes ({@code scheduler.k8s}) ; module coupé : 501 par
 * {@code DisabledModulePorts}.</p>
 */
public interface InfrastructureAccessCheckAdapter {

    /**
     * Interroge l'apiserver de la cible avec un client neuf. Joignable : le résultat, {@code ready}
     * compris. Injoignable, identifiants refusés, kubeconfig inutilisable : erreur
     * {@code KUBECONFIG_UNREACHABLE} (400), dont le message ne cite jamais le kubeconfig.
     */
    Mono<InfrastructureCheck> check(Tenant tenant, KubernetesTarget target);
}
