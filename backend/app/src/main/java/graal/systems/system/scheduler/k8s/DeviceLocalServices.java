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
 * The two LOCAL services that a run on a device can reach (ADR 0027), read from the device's cluster
 * at run launch:
 * <ul>
 *   <li>the device's metadata service ({@code graal.devices.edge.*}, default
 *       {@code addons-dev-edge/edge-edge-svc}) → {@code hostAliases metadata.local} in the pod;</li>
 *   <li>the Akri video broker ({@code graal.devices.video.*}, default
 *       {@code addons-dev-device/akri-udev-video-svc}) → variable {@code VIDEO_BROKER_IP}.</li>
 * </ul>
 * <p>The names were hard-coded in {@code KubernetesJobSchedulerAdapter} (those of the legacy
 * appliance). They are now properties, defaults unchanged.</p>
 *
 * <h2>Absence: said, never silent</h2>
 * <p>Legacy logged {@code "Can find metadata service"} with a stack trace, without saying
 * which device, which service, or what the run was losing. A device WITHOUT these services remains a
 * valid target (a Python run does not need them): their absence does not make the run fail, but it
 * is named — device, {@code namespace/service}, cause (not found, without an address, access denied)
 * and consequence. With the Role bounded to the runs namespace that the platform requires from a device,
 * the cause will be "access denied (403)": it is expected, and it is said.</p>
 */
@Slf4j
@Getter
@Component
public class DeviceLocalServices {

    /** Keys of the FreeMarker model read by {@code job.yaml.ftl} and {@code pod.yaml.ftl}. */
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

    /** The defaults: those of the legacy appliance. */
    public static DeviceLocalServices defaults() {
        return new DeviceLocalServices("addons-dev-edge", "edge-edge-svc", "addons-dev-device", "akri-udev-video-svc");
    }

    /**
     * Puts into the run's model the addresses of the services found on the device's cluster, and
     * logs each absence.
     */
    public void enrich(KubernetesClient client, String deviceId, Map<String, Object> root) {
        resolve(client, deviceId, this.edgeNamespace, this.edgeService,
                "the pod will have no metadata.local alias")
                .ifPresent(ip -> root.put(METADATA_IP, ip));
        resolve(client, deviceId, this.videoNamespace, this.videoService,
                "the pod will have no VIDEO_BROKER_IP (Akri video devices unavailable)")
                .ifPresent(ip -> root.put(VIDEO_BROKER_IP, ip));
    }

    Optional<String> resolve(KubernetesClient client, String deviceId, String namespace, String service, String consequence) {
        String cause;
        try {
            Endpoints endpoints = client.endpoints().inNamespace(namespace).withName(service).get();
            Optional<String> ip = firstAddress(endpoints);
            if (ip.isPresent()) {
                log.info("Device {}: service {}/{} reached as {}", deviceId, namespace, service, ip.get());
                return ip;
            }
            cause = endpoints == null ? "not found" : "no ready address";
        } catch (KubernetesClientException e) {
            cause = e.getCode() == 403 ? "access refused (403) by the Role of the device's kubeconfig"
                    : e.getCode() == 404 ? "not found (404)"
                    : "apiserver error " + e.getCode() + ": " + e.getMessage();
        } catch (RuntimeException e) {
            cause = "error " + e.getClass().getSimpleName() + ": " + e.getMessage();
        }
        log.warn("Device {}: service {}/{} missing — {}; {}. Properties graal.devices.edge.* / graal.devices.video.*",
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
                    // Review of 2026-10-01, item 13: the IP comes from the DEVICE's apiserver, controlled
                    // by a tenant member; it goes into the pod YAML. A literal IP address
                    // and nothing else.
                    if (isIpLiteral(address.getIp())) {
                        return Optional.of(address.getIp());
                    }
                }
            }
        }
        return Optional.empty();
    }
}
