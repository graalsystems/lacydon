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
 * Rebinding DNS (revue sécurité du 2026-10-24, point 2) : le client d'une cible NON FIABLE rejoue la
 * politique d'adresse à sa construction et se connecte à l'adresse validée, épinglée dans le résolveur de
 * SON Vert.x — un DNS qui change de réponse ensuite ne le déplace plus ; le nom vérifié par TLS reste celui
 * de l'URL. Faux DNS : aucune requête réseau.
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
    @DisplayName("pin : apiserver public -> son adresse ; interne hors liste -> refus ; liste blanche -> épinglée ; http ou inconnu -> refus")
    void pinReplaysThePolicy() {
        KubeconfigServerPolicy.Pin pin = this.policy.pin("https://api.cluster.example:6443");
        assertThat(pin.host()).isEqualTo("api.cluster.example");
        assertThat(pin.address().getHostAddress()).isEqualTo("51.15.0.10");
        assertThat(pin.hostsLine()).isEqualTo("51.15.0.10 api.cluster.example\n");

        KubeconfigServerPolicy closed = new KubeconfigServerPolicy("", KubeconfigServerPinTest::resolve);
        assertThatThrownBy(() -> closed.pin("https://rebind.example:443")).isInstanceOf(KubeconfigServerPolicy.RefusedServerException.class);
        assertThat(this.policy.pin("https://rebind.example:443/").address().getHostAddress()).as("URL de la liste blanche").isEqualTo("10.43.0.5");
        assertThatThrownBy(() -> closed.pin("http://api.cluster.example:6443")).isInstanceOf(KubeconfigServerPolicy.RefusedServerException.class);
        assertThatThrownBy(() -> closed.pin("https://inconnu.example:6443")).isInstanceOf(KubeconfigServerPolicy.RefusedServerException.class);
    }

    @Test
    @DisplayName("le Vert.x épinglé envoie le nom de l'apiserver à l'adresse validée, sans DNS (nom inexistant joint quand même)")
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
                    new KubeconfigServerPolicy.Pin("apiserver.inexistant.invalid", InetAddress.getLoopbackAddress()));
            client = new KubernetesClientBuilder().withHttpClientFactory(new Vertx5HttpClientFactory(vertx))
                    .withConfig(new ConfigBuilder().withMasterUrl("http://apiserver.inexistant.invalid:" + port)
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
    @DisplayName("fabrique : la cible NON FIABLE dont le nom résout désormais vers une adresse interne n'obtient pas de client ; la même, de confiance, si")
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
