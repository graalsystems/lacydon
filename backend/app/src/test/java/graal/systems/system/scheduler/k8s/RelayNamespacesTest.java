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
 * 2026-10-26 : le namespace où graal-api JOINT une charge servie est celui de son infrastructure, sinon
 * {@code graal.run.namespace} — lu au dépôt (sans le droit de l'appelant), jamais un nom invalide dans une URL.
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
    @DisplayName("namespace de l'infrastructure ; sans namespace propre, absente, sans id ou invalide : graal.run.namespace")
    void namespaceOfTheInfrastructure() {
        infrastructure("inf-demo", "graal-demo");
        infrastructure("inf-plateforme", null);
        infrastructure("inf-invalide", "Pas.Un.Label");
        Mockito.when(this.infrastructures.findInfrastructureById(any(), eq("inf-absente"))).thenReturn(Mono.empty());
        RelayNamespaces relay = new RelayNamespaces(this.infrastructures, namespaces());

        assertThat(relay.of(tenant(), "inf-demo").block()).isEqualTo("graal-demo");
        assertThat(relay.of(tenant(), "inf-plateforme").block()).isEqualTo("graal-run");
        assertThat(relay.of(tenant(), "inf-absente").block()).isEqualTo("graal-run");
        assertThat(relay.of(tenant(), "inf-invalide").block()).isEqualTo("graal-run");
        assertThat(relay.of(tenant(), null).block()).isEqualTo("graal-run");
    }

    @Test
    @DisplayName("revue du 2026-10-26 : infrastructure NON fiable, namespace de la plateforme ou kube-* : jamais suivis")
    void untrustedPlatformAndSystemNamespacesAreNeverFollowed() {
        infrastructure("inf-locataire", "kube-system", false);
        infrastructure("inf-locataire-2", "equipe-data", false);
        infrastructure("inf-graal", "graal");
        infrastructure("inf-kube", "kube-public");
        RelayNamespaces relay = new RelayNamespaces(this.infrastructures, namespaces());
        for (String id : new String[]{"inf-locataire", "inf-locataire-2", "inf-graal", "inf-kube"}) {
            assertThat(relay.of(tenant(), id).block()).as(id).isEqualTo("graal-run");
        }
    }

    @Test
    @DisplayName("gardé 60 s : une seule lecture au dépôt pour des appels répétés")
    void cached() {
        infrastructure("inf-demo", "graal-demo");
        RelayNamespaces relay = new RelayNamespaces(this.infrastructures, namespaces());
        for (int i = 0; i < 5; i++) {
            assertThat(relay.of(tenant(), "inf-demo").block()).isEqualTo("graal-demo");
        }
        Mockito.verify(this.infrastructures, Mockito.times(1)).findInfrastructureById(any(), eq("inf-demo"));
    }

    @Test
    @DisplayName("flux : l'adresse d'amorçage dans le namespace de son infrastructure ; endpoint : l'amont dans ce namespace")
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
