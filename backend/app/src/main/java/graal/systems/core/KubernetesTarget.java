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
     * The namespace where graal launches workloads on this target (2026-10-23). Empty = the configured
     * execution namespace ({@code graal.run.namespace}). A DNS-1123 name (label, 63 characters at
     * most), never created by graal: it must exist, and the kubeconfig must carry there the permissions that
     * {@code POST /infrastructures/{id}/check} verifies.
     */
    private String namespace;

    /**
     * Target of a cluster controlled by the tenant (2026-10-24): never serialized or read from a body
     * (mixin {@code @JsonIgnore}), set by the infrastructure repository according to {@code trusted}, and by
     * {@code InfrastructureManager} before checking a target written by a tenant administrator.
     * Its client replays the apiserver address policy at construction and pins the validated IP
     * ({@code DefaultKubernetesClientFactory}). It is part of {@code equals}: a distinct client.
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
