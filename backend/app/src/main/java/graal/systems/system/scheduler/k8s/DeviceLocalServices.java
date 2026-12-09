package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import io.fabric8.kubernetes.api.model.EndpointAddress;
import io.fabric8.kubernetes.api.model.EndpointSubset;
import io.fabric8.kubernetes.api.model.Endpoints;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Les deux services LOCAUX qu'un run sur un appareil peut joindre (ADR 0027), lus sur le cluster de
 * l'appareil au lancement du run :
 * <ul>
 *   <li>le service de métadonnées de l'appareil ({@code graal.devices.edge.*}, défaut
 *       {@code addons-dev-edge/edge-edge-svc}) → {@code hostAliases metadata.local} dans le pod ;</li>
 *   <li>le courtier vidéo Akri ({@code graal.devices.video.*}, défaut
 *       {@code addons-dev-device/akri-udev-video-svc}) → variable {@code VIDEO_BROKER_IP}.</li>
 * </ul>
 * <p>Les noms étaient écrits en dur dans {@code KubernetesJobSchedulerAdapter} (ceux de l'appliance
 * du legacy). Ils sont désormais des propriétés, défauts inchangés.</p>
 *
 * <h2>Absence : dite, jamais tue</h2>
 * <p>Le legacy journalisait {@code "Can find metadata service"} avec une pile d'appels, sans dire
 * quel appareil, quel service, ni ce que le run perdait. Un appareil SANS ces services reste un
 * cible valable (un run Python n'en a pas besoin) : l'absence ne fait pas échouer le run, mais elle
 * est nommée — appareil, {@code namespace/service}, cause (introuvable, sans adresse, accès refusé)
 * et conséquence. Avec le Role borné au namespace des runs que la plateforme exige d'un appareil,
 * la cause sera « accès refusé (403) » : c'est attendu, et c'est dit.</p>
 */
@Slf4j
@Getter
@Component
public class DeviceLocalServices {

    /** Clés du modèle FreeMarker lues par {@code job.yaml.ftl} et {@code pod.yaml.ftl}. */
    static final String METADATA_IP = "metadataServiceLocalIp";
    static final String VIDEO_BROKER_IP = "videoBrokerServiceLocalIp";

    private final String edgeNamespace;
    private final String edgeService;
    private final String videoNamespace;
    private final String videoService;

    public DeviceLocalServices(
            @Value("${graal.devices.edge.namespace:addons-dev-edge}") String edgeNamespace,
            @Value("${graal.devices.edge.service:edge-edge-svc}") String edgeService,
            @Value("${graal.devices.video.namespace:addons-dev-device}") String videoNamespace,
            @Value("${graal.devices.video.service:akri-udev-video-svc}") String videoService) {
        this.edgeNamespace = edgeNamespace;
        this.edgeService = edgeService;
        this.videoNamespace = videoNamespace;
        this.videoService = videoService;
    }

    /** Les défauts : ceux de l'appliance du legacy. */
    public static DeviceLocalServices defaults() {
        return new DeviceLocalServices("addons-dev-edge", "edge-edge-svc", "addons-dev-device", "akri-udev-video-svc");
    }

    /**
     * Pose dans le modèle du run les adresses des services trouvés sur le cluster de l'appareil, et
     * journalise chaque absence.
     */
    public void enrich(KubernetesClient client, String deviceId, Map<String, Object> root) {
        resolve(client, deviceId, this.edgeNamespace, this.edgeService,
                "le pod n'aura pas d'alias metadata.local")
                .ifPresent(ip -> root.put(METADATA_IP, ip));
        resolve(client, deviceId, this.videoNamespace, this.videoService,
                "le pod n'aura pas de VIDEO_BROKER_IP (périphériques vidéo Akri indisponibles)")
                .ifPresent(ip -> root.put(VIDEO_BROKER_IP, ip));
    }

    Optional<String> resolve(KubernetesClient client, String deviceId, String namespace, String service, String consequence) {
        String cause;
        try {
            Endpoints endpoints = client.endpoints().inNamespace(namespace).withName(service).get();
            Optional<String> ip = firstAddress(endpoints);
            if (ip.isPresent()) {
                log.info("Appareil {} : service {}/{} joint en {}", deviceId, namespace, service, ip.get());
                return ip;
            }
            cause = endpoints == null ? "introuvable" : "aucune adresse prête";
        } catch (KubernetesClientException e) {
            cause = e.getCode() == 403 ? "accès refusé (403) par le Role du kubeconfig de l'appareil"
                    : e.getCode() == 404 ? "introuvable (404)"
                    : "erreur de l'apiserver " + e.getCode() + " : " + e.getMessage();
        } catch (RuntimeException e) {
            cause = "erreur " + e.getClass().getSimpleName() + " : " + e.getMessage();
        }
        log.warn("Appareil {} : service {}/{} absent — {} ; {}. Propriétés graal.devices.edge.* / graal.devices.video.*",
                deviceId, namespace, service, cause, consequence);
        return Optional.empty();
    }

    private static final java.util.regex.Pattern IPV4 =
            java.util.regex.Pattern.compile("(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)(\\.(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)){3}");
    private static final java.util.regex.Pattern IPV6 = java.util.regex.Pattern.compile("[0-9A-Fa-f:]{2,39}");

    static boolean isIpLiteral(String ip) {
        return ip != null && (IPV4.matcher(ip).matches() || (ip.contains(":") && IPV6.matcher(ip).matches()));
    }

    private static Optional<String> firstAddress(Endpoints endpoints) {
        if (endpoints == null || endpoints.getSubsets() == null) {
            return Optional.empty();
        }
        for (EndpointSubset subset : endpoints.getSubsets()) {
            List<EndpointAddress> addresses = subset.getAddresses();
            if (addresses != null) {
                for (EndpointAddress address : addresses) {
                    // Revue du 2026-10-01, point 13 : l'IP vient de l'apiserver du DEVICE, contrôlé
                    // par un membre du locataire ; elle part dans le YAML du pod. Une adresse IP
                    // littérale et rien d'autre.
                    if (isIpLiteral(address.getIp())) {
                        return Optional.of(address.getIp());
                    }
                }
            }
        }
        return Optional.empty();
    }
}
