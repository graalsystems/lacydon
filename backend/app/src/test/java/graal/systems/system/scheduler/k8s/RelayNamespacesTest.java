package graal.systems.system.scheduler.k8s;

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
import graal.systems.k8s.NamespaceUtils;
import graal.systems.system.Infrastructure;
import graal.systems.system.Stream;
import graal.systems.system.adapter.InfrastructureRepositoryAdapter;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import reactor.core.publisher.Mono;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;

/**
 * 2026-10-26: the namespace where graal-api REACHES a served workload is that of its infrastructure, otherwise
 * {@code graal.run.namespace} — read from the repository (without the caller's permission), never an invalid name in a URL.
 */
class RelayNamespacesTest {

    private final InfrastructureRepositoryAdapter infrastructures = Mockito.mock(InfrastructureRepositoryAdapter.class);

    private static NamespaceUtils namespaces() {
        NamespaceUtils namespaces = new NamespaceUtils();
        namespaces.setRunNamespace("graal-run");
        return namespaces;
    }

    private static Tenant tenant() {
        Tenant tenant = new Tenant();
        tenant.setId("energie-demo");
        return tenant;
    }

    private void infrastructure(String id, String namespace) {
        infrastructure(id, namespace, true);
    }

    private void infrastructure(String id, String namespace, boolean trusted) {
        KubernetesTarget target = new KubernetesTarget();
        target.setNamespace(namespace);
        Infrastructure infrastructure = new Infrastructure();
        infrastructure.setId(id);
        infrastructure.setTarget(target);
        infrastructure.setTrusted(trusted);
        Mockito.when(this.infrastructures.findInfrastructureById(any(), eq(id))).thenReturn(Mono.just(infrastructure));
    }

    @Test
    @DisplayName("infrastructure's namespace; without its own namespace, absent, without id or invalid: graal.run.namespace")
    void namespaceOfTheInfrastructure() {
        infrastructure("inf-demo", "graal-demo");
        infrastructure("inf-platform", null);
        infrastructure("inf-invalid", "Pas.Un.Label");
        Mockito.when(this.infrastructures.findInfrastructureById(any(), eq("inf-absent"))).thenReturn(Mono.empty());
        RelayNamespaces relay = new RelayNamespaces(this.infrastructures, namespaces());

        assertThat(relay.of(tenant(), "inf-demo").block()).isEqualTo("graal-demo");
        assertThat(relay.of(tenant(), "inf-platform").block()).isEqualTo("graal-run");
        assertThat(relay.of(tenant(), "inf-absent").block()).isEqualTo("graal-run");
        assertThat(relay.of(tenant(), "inf-invalid").block()).isEqualTo("graal-run");
        assertThat(relay.of(tenant(), null).block()).isEqualTo("graal-run");
    }

    @Test
    @DisplayName("review of 2026-10-26: UNtrusted infrastructure, platform namespace or kube-*: never followed")
    void untrustedPlatformAndSystemNamespacesAreNeverFollowed() {
        infrastructure("inf-tenant", "kube-system", false);
        infrastructure("inf-tenant-2", "team-data", false);
        infrastructure("inf-graal", "graal");
        infrastructure("inf-kube", "kube-public");
        RelayNamespaces relay = new RelayNamespaces(this.infrastructures, namespaces());
        for (String id : new String[]{"inf-tenant", "inf-tenant-2", "inf-graal", "inf-kube"}) {
            assertThat(relay.of(tenant(), id).block()).as(id).isEqualTo("graal-run");
        }
    }

    @Test
    @DisplayName("cached for 60 s: a single repository read for repeated calls")
    void cached() {
        infrastructure("inf-demo", "graal-demo");
        RelayNamespaces relay = new RelayNamespaces(this.infrastructures, namespaces());
        for (int i = 0; i < 5; i++) {
            assertThat(relay.of(tenant(), "inf-demo").block()).isEqualTo("graal-demo");
        }
        Mockito.verify(this.infrastructures, Mockito.times(1)).findInfrastructureById(any(), eq("inf-demo"));
    }

    @Test
    @DisplayName("streams: the bootstrap address in its infrastructure's namespace; endpoint: the upstream in that namespace")
    void streamAndEndpointFollowTheNamespace() {
        infrastructure("inf-demo", "graal-demo");
        KubernetesStreamSchedulerAdapter streams = StreamTemplateComplianceTest.adapter();
        streams.setRelayNamespaces(new RelayNamespaces(this.infrastructures, namespaces()));
        Stream stream = StreamTemplateComplianceTest.stream("kafka");
        stream.setInfrastructureId("inf-demo");
        String name = KubernetesStreamSchedulerAdapter.resourceName(stream.getId());
        assertThat(streams.relayAddress(tenant(), stream).block()).isEqualTo(name + ".graal-demo.svc:9092");
        stream.setInfrastructureId(null);
        assertThat(streams.relayAddress(tenant(), stream).block()).isEqualTo(name + ".graal-run.svc:9092");
    }
}
