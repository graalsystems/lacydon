package graal.systems.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.KubernetesTarget;
import io.fabric8.kubernetes.api.model.ConfigMapBuilder;
import io.fabric8.kubernetes.client.ConfigBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientBuilder;
import io.fabric8.kubernetes.client.server.mock.KubernetesMockServer;
import io.fabric8.kubernetes.client.vertx5.Vertx5HttpClientFactory;
import io.vertx.core.Vertx;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * DNS rebinding (security review of 2026-10-24, item 2): the client of an UNTRUSTED target replays the
 * address policy at construction and connects to the validated address, pinned in the resolver of
 * ITS Vert.x — a DNS that changes its answer afterwards no longer moves it; the name verified by TLS remains
 * that of the URL. Fake DNS: no network request.
 */
class KubeconfigServerPinTest {

    static InetAddress[] resolve(String host) throws UnknownHostException {
        return switch (host) {
            case "api.cluster.example" -> new InetAddress[]{InetAddress.getByAddress(host, new byte[]{51, 15, 0, 10})};
            case "rebind.example" -> new InetAddress[]{InetAddress.getByAddress(host, new byte[]{10, 43, 0, 5})};
            default -> throw new UnknownHostException(host);
        };
    }

    private final KubeconfigServerPolicy policy = new KubeconfigServerPolicy("https://rebind.example:443", KubeconfigServerPinTest::resolve);

    @Test
    @DisplayName("pin: public apiserver -> its address; internal outside the list -> refusal; allow list -> pinned; http or unknown -> refusal")
    void pinReplaysThePolicy() {
        KubeconfigServerPolicy.Pin pin = this.policy.pin("https://api.cluster.example:6443");
        assertThat(pin.host()).isEqualTo("api.cluster.example");
        assertThat(pin.address().getHostAddress()).isEqualTo("51.15.0.10");
        assertThat(pin.hostsLine()).isEqualTo("51.15.0.10 api.cluster.example\n");

        KubeconfigServerPolicy closed = new KubeconfigServerPolicy("", KubeconfigServerPinTest::resolve);
        assertThatThrownBy(() -> closed.pin("https://rebind.example:443")).isInstanceOf(KubeconfigServerPolicy.RefusedServerException.class);
        assertThat(this.policy.pin("https://rebind.example:443/").address().getHostAddress()).as("allow-listed URL").isEqualTo("10.43.0.5");
        assertThatThrownBy(() -> closed.pin("http://api.cluster.example:6443")).isInstanceOf(KubeconfigServerPolicy.RefusedServerException.class);
        assertThatThrownBy(() -> closed.pin("https://unknown.example:6443")).isInstanceOf(KubeconfigServerPolicy.RefusedServerException.class);
    }

    @Test
    @DisplayName("the pinned Vert.x sends the apiserver name to the validated address, without DNS (a nonexistent name is reached anyway)")
    void thePinnedVertxConnectsToTheValidatedAddress() {
        KubernetesMockServer server = new KubernetesMockServer(false);
        server.init();
        Vertx vertx = null;
        KubernetesClient client = null;
        try (KubernetesClient direct = server.createClient()) {
            server.expect().get().withPath("/api/v1/namespaces/ns/configmaps/joint")
                    .andReturn(200, new ConfigMapBuilder().withNewMetadata().withName("joint").withNamespace("ns").endMetadata().build()).always();
            int port = direct.getMasterUrl().getPort();
            vertx = DefaultKubernetesClientFactory.pinnedVertx(
                    new KubeconfigServerPolicy.Pin("apiserver.missing.invalid", InetAddress.getLoopbackAddress()));
            client = new KubernetesClientBuilder().withHttpClientFactory(new Vertx5HttpClientFactory(vertx))
                    .withConfig(new ConfigBuilder().withMasterUrl("http://apiserver.missing.invalid:" + port)
                            .withRequestRetryBackoffLimit(0).build())
                    .build();

            assertThat(client.configMaps().inNamespace("ns").withName("joint").get()).isNotNull();
        } finally {
            if (client != null) {
                client.close();
            }
            if (vertx != null) {
                vertx.close();
            }
            server.destroy();
        }
    }

    @Test
    @DisplayName("factory: the UNTRUSTED target whose name now resolves to an internal address gets no client; the same one, trusted, does")
    void theFactoryReplaysThePolicyForAnUntrustedTarget() {
        DefaultKubernetesClientFactory factory = new DefaultKubernetesClientFactory();
        factory.setKubeconfigServerPolicy(new KubeconfigServerPolicy("", KubeconfigServerPinTest::resolve));
        KubernetesTarget target = new KubernetesTarget();
        target.setKubeconfig("""
                apiVersion: v1
                kind: Config
                clusters: [{name: c, cluster: {server: 'https://rebind.example:6443'}}]
                users: [{name: u, user: {token: redacted}}]
                contexts: [{name: c, context: {cluster: c, user: u}}]
                current-context: c
                """);
        target.setUntrusted(true);

        assertThatThrownBy(() -> factory.usingFreshKubeClient(target, c -> 1).block(Duration.ofSeconds(10)))
                .isInstanceOf(KubeconfigServerPolicy.RefusedServerException.class);

        target.setUntrusted(false);
        assertThat(factory.usingFreshKubeClient(target, c -> 1).block(Duration.ofSeconds(10))).isEqualTo(1);
    }
}
