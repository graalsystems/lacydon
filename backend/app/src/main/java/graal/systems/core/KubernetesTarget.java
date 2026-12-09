package graal.systems.core;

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

import lombok.Data;

import jakarta.validation.constraints.NotBlank;

@Data
public class KubernetesTarget extends Target {

    @NotBlank
    private String context = "default";

    @NotBlank
    private String type = "kubernetes";
    /**
     * The Kubernetes cluster type, can be: baremetal (via Rancher or other), aks, eks...
     */
    private String subtype = "baremetal"; // aks, eks ...
    /**
     * The authentication and access mode, can be: kubeconfig, azure...
     */
    @NotBlank
    private String mode = "kubeconfig"; // or azure or frompod

    private String kubeconfig;

    /**
     * Le namespace où graal lance les charges sur cette cible (2026-10-23). Vide = le namespace
     * d'exécution configuré ({@code graal.run.namespace}). Un nom DNS-1123 (label, 63 caractères au
     * plus), jamais créé par graal : il doit exister, et le kubeconfig y porter les droits que
     * {@code POST /infrastructures/{id}/check} vérifie.
     */
    private String namespace;

    /**
     * Cible d'un cluster contrôlé par le locataire (2026-10-24) : jamais sérialisée ni lue d'un corps
     * (mixin {@code @JsonIgnore}), posée par le dépôt des infrastructures d'après {@code trusted}, et par
     * {@code InfrastructureManager} avant de vérifier une cible écrite par un administrateur de locataire.
     * Son client rejoue la politique d'adresse de l'apiserver à la construction et épingle l'IP validée
     * ({@code DefaultKubernetesClientFactory}). Elle entre dans {@code equals} : un client distinct.
     */
    private boolean untrusted;

    private Ingress ingress;

    @Data
    public static class Ingress {
        private String hostname;
        private int port;
        private String tlsSecretName = "aks-ingress-secret";
    }

}
