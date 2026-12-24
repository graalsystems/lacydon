package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.common.FreemarkerRenderer;
import graal.systems.core.InternalException;
import graal.systems.core.KubernetesTarget;
import graal.systems.core.Tenant;
import graal.systems.core.WorkspaceKeys;
import graal.systems.k8s.KubernetesClientFactory;
import graal.systems.k8s.KubernetesUtils;
import graal.systems.k8s.NamespaceUtils;
import graal.systems.system.Infrastructure;
import graal.systems.system.Workspace;
import graal.systems.system.port.InfrastructureManagerInputPort;
import graal.systems.system.port.InstanceTypeManagerInputPort;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Security review of 2026-10-24, points 1 and 7: a workspace (like an endpoint, a stream, a
 * warehouse) is not created on an UNTRUSTED infrastructure. Explicit refusal, without touching the cluster. Since
 * 2026-10-26, workspaces, endpoints and streams follow the namespace of a TRUSTED infrastructure
 * ({@link RelayNamespaces}); the warehouse, reached through its public address, stays refused outside
 * {@code graal.run.namespace}.
 */
class RelayedWorkloadsTest {

    private static Infrastructure infrastructure(boolean trusted, String namespace) {
        KubernetesTarget target = new KubernetesTarget();
        target.setNamespace(namespace);
        Infrastructure infrastructure = new Infrastructure();
        infrastructure.setId("inf-1");
        infrastructure.setTarget(target);
        infrastructure.setTrusted(trusted);
        return infrastructure;
    }

    private static Tenant tenant() {
        Tenant tenant = new Tenant();
        tenant.setId("energie-demo");
        return tenant;
    }

    private static NamespaceUtils namespaces() {
        NamespaceUtils namespaces = new NamespaceUtils();
        namespaces.setRunNamespace("graal-run");
        return namespaces;
    }

    @Test
    @DisplayName("workspace on an untrusted infrastructure (own namespace or not): 400 INFRASTRUCTURE_WORKLOAD_UNSUPPORTED, cluster never contacted")
    void aWorkspaceIsRefusedOnAnUntrustedInfrastructure() {
        for (Infrastructure infrastructure : new Infrastructure[]{infrastructure(false, null), infrastructure(false, "team-data")}) {
            KubernetesClientFactory clients = Mockito.mock(KubernetesClientFactory.class);
            InfrastructureManagerInputPort infrastructures = Mockito.mock(InfrastructureManagerInputPort.class);
            when(infrastructures.findInfrastructureById(any(), eq("inf-1"))).thenReturn(Mono.just(infrastructure));
            InstanceTypeManagerInputPort instanceTypes = Mockito.mock(InstanceTypeManagerInputPort.class);
            when(instanceTypes.findInstanceTypes(any())).thenReturn(Flux.empty());
            RuntimeImageResolver images = Mockito.mock(RuntimeImageResolver.class);
            when(images.require(anyString())).thenReturn("registry.example.com/graal-runtime/jupyter:1@sha256:" + "a".repeat(64));
            WorkspaceKeys keys = Mockito.mock(WorkspaceKeys.class);
            when(keys.enabled()).thenReturn(true);
            KubernetesWorkspaceSchedulerAdapter adapter = new KubernetesWorkspaceSchedulerAdapter(clients, new FreemarkerRenderer(Optional.empty()),
                    infrastructures, instanceTypes, Mockito.mock(KubernetesUtils.class), namespaces(), images,
                    Mockito.mock(RunNetworkPolicies.class), keys);
            Workspace workspace = new Workspace();
            workspace.setId("ws-1");
            workspace.setType(RuntimeImageResolver.JUPYTER);
            workspace.setInfrastructureId("inf-1");

            StepVerifier.create(adapter.create(tenant(), workspace))
                    .verifyErrorSatisfies(e -> assertThat(e).isInstanceOfSatisfying(InternalException.class, i -> {
                        assertThat(i.getError().getCode()).isEqualTo("INFRASTRUCTURE_WORKLOAD_UNSUPPORTED");
                        assertThat(i.getError().getMessage()).contains("workspace");
                    }));
            verifyNoInteractions(clients);
        }
    }

    @Test
    @DisplayName("trusted infrastructure on graal.run.namespace (or without its own namespace): accepted; the other served workloads follow the same rule")
    void aTrustedInfrastructureOnThePlatformNamespaceIsAccepted() {
        assertThat(RelayedWorkloads.refusal(tenant(), infrastructure(true, null), namespaces(), "endpoint")).isEmpty();
        assertThat(RelayedWorkloads.refusal(tenant(), infrastructure(true, "graal-run"), namespaces(), "stream")).isEmpty();
        assertThat(RelayedWorkloads.refusal(tenant(), infrastructure(false, null), namespaces(), "data warehouse"))
                .hasValueSatisfying(e -> assertThat(e.getError().getMessage()).contains("data warehouse").contains("trusted = false"));
        for (String kind : new String[]{"workspace", "endpoint", "stream"}) {
            assertThat(RelayedWorkloads.refusal(tenant(), infrastructure(true, "team-data"), namespaces(), kind))
                    .as("%s on a trusted infrastructure with its own namespace: graal-api reaches it in that namespace", kind).isEmpty();
        }
        for (String forbidden : new String[]{"graal", "kube-system"}) {
            assertThat(RelayedWorkloads.refusal(tenant(), infrastructure(true, forbidden), namespaces(), "workspace"))
                    .as("review of 2026-10-26: %s, even trusted", forbidden)
                    .hasValueSatisfying(e -> assertThat(e.getError().getMessage()).contains(forbidden).contains("platform"));
        }
        assertThat(RelayedWorkloads.refusal(tenant(), infrastructure(true, "team-data"), namespaces(), "data warehouse"))
                .hasValueSatisfying(e -> assertThat(e.getError().getMessage()).contains("team-data").contains("graal-run"));
    }

    @Test
    @DisplayName("2026-10-26: workspace or endpoint on a trusted infrastructure of ANOTHER cluster: refused (graal-api would not reach it)")
    void aServedWorkloadOnAnotherClusterIsRefused() {
        KubernetesClientFactory otherCluster = Mockito.mock(KubernetesClientFactory.class);
        when(otherCluster.isPlatformCluster(any())).thenReturn(false);
        KubernetesClientFactory sameCluster = Mockito.mock(KubernetesClientFactory.class);
        when(sameCluster.isPlatformCluster(any())).thenReturn(true);
        for (String kind : new String[]{"workspace", "endpoint"}) {
            assertThat(RelayedWorkloads.refusal(tenant(), infrastructure(true, null), namespaces(), kind, otherCluster))
                    .hasValueSatisfying(e -> assertThat(e.getError().getMessage()).contains("not graal-api's"));
            assertThat(RelayedWorkloads.refusal(tenant(), infrastructure(true, "team-data"), namespaces(), kind, sameCluster)).isEmpty();
        }
        assertThat(RelayedWorkloads.refusal(tenant(), infrastructure(false, null), namespaces(), "workspace", sameCluster))
                .as("untrusted: the previous refusal, unchanged").hasValueSatisfying(e -> assertThat(e.getError().getMessage()).contains("trusted = false"));
    }
}
