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
 * Revue sécurité du 2026-10-24, points 1 et 7 : un espace de travail (comme un endpoint, un flux, un
 * entrepôt) n'est pas créé sur une infrastructure NON fiable. Refus nommé, sans toucher au cluster. Depuis le
 * 2026-10-26, espace, endpoint et flux suivent le namespace d'une infrastructure FIABLE ({@link RelayNamespaces}) ;
 * l'entrepôt, joint par son adresse publique, reste refusé hors de {@code graal.run.namespace}.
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
    @DisplayName("espace de travail sur une infrastructure non fiable (namespace propre ou non) : 400 INFRASTRUCTURE_WORKLOAD_UNSUPPORTED, cluster jamais joint")
    void aWorkspaceIsRefusedOnAnUntrustedInfrastructure() {
        for (Infrastructure infrastructure : new Infrastructure[]{infrastructure(false, null), infrastructure(false, "equipe-data")}) {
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
    @DisplayName("infrastructure de confiance sur graal.run.namespace (ou sans namespace propre) : accepté ; les autres charges servies suivent la même règle")
    void aTrustedInfrastructureOnThePlatformNamespaceIsAccepted() {
        assertThat(RelayedWorkloads.refusal(tenant(), infrastructure(true, null), namespaces(), "endpoint")).isEmpty();
        assertThat(RelayedWorkloads.refusal(tenant(), infrastructure(true, "graal-run"), namespaces(), "stream")).isEmpty();
        assertThat(RelayedWorkloads.refusal(tenant(), infrastructure(false, null), namespaces(), "data warehouse"))
                .hasValueSatisfying(e -> assertThat(e.getError().getMessage()).contains("data warehouse").contains("trusted = false"));
        for (String kind : new String[]{"workspace", "endpoint", "stream"}) {
            assertThat(RelayedWorkloads.refusal(tenant(), infrastructure(true, "equipe-data"), namespaces(), kind))
                    .as("%s sur une infrastructure fiable à namespace propre : graal-api la joint dans ce namespace", kind).isEmpty();
        }
        for (String forbidden : new String[]{"graal", "kube-system"}) {
            assertThat(RelayedWorkloads.refusal(tenant(), infrastructure(true, forbidden), namespaces(), "workspace"))
                    .as("revue du 2026-10-26 : %s, même fiable", forbidden)
                    .hasValueSatisfying(e -> assertThat(e.getError().getMessage()).contains(forbidden).contains("platform"));
        }
        assertThat(RelayedWorkloads.refusal(tenant(), infrastructure(true, "equipe-data"), namespaces(), "data warehouse"))
                .hasValueSatisfying(e -> assertThat(e.getError().getMessage()).contains("equipe-data").contains("graal-run"));
    }

    @Test
    @DisplayName("2026-10-26 : espace ou endpoint sur une infrastructure fiable d'un AUTRE cluster : refusé (graal-api ne la joindrait pas)")
    void aServedWorkloadOnAnotherClusterIsRefused() {
        KubernetesClientFactory autreCluster = Mockito.mock(KubernetesClientFactory.class);
        when(autreCluster.isPlatformCluster(any())).thenReturn(false);
        KubernetesClientFactory memeCluster = Mockito.mock(KubernetesClientFactory.class);
        when(memeCluster.isPlatformCluster(any())).thenReturn(true);
        for (String kind : new String[]{"workspace", "endpoint"}) {
            assertThat(RelayedWorkloads.refusal(tenant(), infrastructure(true, null), namespaces(), kind, autreCluster))
                    .hasValueSatisfying(e -> assertThat(e.getError().getMessage()).contains("not graal-api's"));
            assertThat(RelayedWorkloads.refusal(tenant(), infrastructure(true, "equipe-data"), namespaces(), kind, memeCluster)).isEmpty();
        }
        assertThat(RelayedWorkloads.refusal(tenant(), infrastructure(false, null), namespaces(), "workspace", memeCluster))
                .as("non fiable : le refus d'avant, inchangé").hasValueSatisfying(e -> assertThat(e.getError().getMessage()).contains("trusted = false"));
    }
}
