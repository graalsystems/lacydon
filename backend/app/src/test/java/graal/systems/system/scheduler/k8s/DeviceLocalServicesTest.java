package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.fabric8.kubernetes.api.model.EndpointsBuilder;
import io.fabric8.kubernetes.api.model.Status;
import io.fabric8.kubernetes.api.model.StatusBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.server.mock.KubernetesMockServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ADR 0027 : les services locaux d'un appareil (métadonnées, courtier vidéo Akri) sont des
 * PROPRIÉTÉS (défauts = les noms du legacy), et leur absence est journalisée en nommant l'appareil,
 * le service, la cause et la conséquence — le run, lui, n'échoue pas.
 */
class DeviceLocalServicesTest {

    private final KubernetesMockServer server = new KubernetesMockServer(false);
    private KubernetesClient client;
    private ListAppender<ILoggingEvent> logs;
    private Logger logger;

    @BeforeEach
    void start() {
        this.server.init();
        this.client = this.server.createClient();
        this.logger = (Logger) LoggerFactory.getLogger(DeviceLocalServices.class);
        this.logs = new ListAppender<>();
        this.logs.start();
        this.logger.addAppender(this.logs);
    }

    @AfterEach
    void stop() {
        this.logger.detachAppender(this.logs);
        this.client.close();
        this.server.destroy();
    }

    @Test
    @DisplayName("les défauts sont les noms du legacy ; les propriétés les remplacent")
    void defaultsAreTheLegacyNames() {
        DeviceLocalServices defaults = DeviceLocalServices.defaults();
        assertThat(defaults.getEdgeNamespace()).isEqualTo("addons-dev-edge");
        assertThat(defaults.getEdgeService()).isEqualTo("edge-edge-svc");
        assertThat(defaults.getVideoNamespace()).isEqualTo("addons-dev-device");
        assertThat(defaults.getVideoService()).isEqualTo("akri-udev-video-svc");
    }

    @Test
    @DisplayName("services trouvés (noms configurés) : leurs adresses entrent dans le modèle du run")
    void servicesFound() {
        DeviceLocalServices services = new DeviceLocalServices("edge", "meta", "akri", "video");
        this.server.expect().get().withPath("/api/v1/namespaces/edge/endpoints/meta")
                .andReturn(200, new EndpointsBuilder().withNewMetadata().withName("meta").endMetadata()
                        .addNewSubset().addNewAddress().withIp("10.42.0.7").endAddress().endSubset().build()).once();
        this.server.expect().get().withPath("/api/v1/namespaces/akri/endpoints/video")
                .andReturn(200, new EndpointsBuilder().withNewMetadata().withName("video").endMetadata()
                        .addNewSubset().addNewAddress().withIp("10.42.0.9").endAddress().endSubset().build()).once();

        Map<String, Object> root = new HashMap<>();
        services.enrich(this.client, "device-1", root);

        assertThat(root).containsEntry(DeviceLocalServices.METADATA_IP, "10.42.0.7")
                .containsEntry(DeviceLocalServices.VIDEO_BROKER_IP, "10.42.0.9");
        assertThat(this.logs.list).noneMatch(e -> e.getLevel() == Level.WARN);
    }

    @Test
    @DisplayName("service absent ou interdit (403) : rien dans le modèle, et un WARN qui nomme appareil, service, cause et conséquence")
    void absenceIsLoggedExplicitly() {
        DeviceLocalServices services = DeviceLocalServices.defaults();
        Status forbidden = new StatusBuilder().withCode(403).withReason("Forbidden").withMessage("endpoints is forbidden").build();
        this.server.expect().get().withPath("/api/v1/namespaces/addons-dev-edge/endpoints/edge-edge-svc")
                .andReturn(403, forbidden).once();
        // Le courtier vidéo : pas d'attente déclarée → 404 de l'apiserver simulé.

        Map<String, Object> root = new HashMap<>();
        services.enrich(this.client, "device-1", root);

        assertThat(root).doesNotContainKeys(DeviceLocalServices.METADATA_IP, DeviceLocalServices.VIDEO_BROKER_IP);
        assertThat(this.logs.list).filteredOn(e -> e.getLevel() == Level.WARN).hasSize(2)
                .anySatisfy(e -> assertThat(e.getFormattedMessage())
                        .contains("device-1").contains("addons-dev-edge/edge-edge-svc").contains("403").contains("metadata.local"))
                .anySatisfy(e -> assertThat(e.getFormattedMessage())
                        .contains("device-1").contains("addons-dev-device/akri-udev-video-svc").contains("introuvable").contains("VIDEO_BROKER_IP"));
    }

    @Test
    @DisplayName("revue point 13 : une « IP » qui n'en est pas une (injection YAML) est écartée ; IPv4 et IPv6 littérales passent")
    void onlyIpLiterals() {
        assertThat(DeviceLocalServices.isIpLiteral("10.42.0.7")).isTrue();
        assertThat(DeviceLocalServices.isIpLiteral("fd00::7")).isTrue();
        assertThat(DeviceLocalServices.isIpLiteral("10.0.0.1\"\n  - name: X")).isFalse();
        assertThat(DeviceLocalServices.isIpLiteral("metadata.local")).isFalse();
        assertThat(DeviceLocalServices.isIpLiteral("999.1.1.1")).isFalse();
        assertThat(DeviceLocalServices.isIpLiteral(null)).isFalse();
    }
}
