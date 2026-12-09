package graal.systems.system.scheduler.k8s;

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

import graal.systems.common.FreemarkerRenderer;
import graal.systems.core.KubernetesTarget;
import io.fabric8.kubernetes.api.model.EndpointSubset;
import io.fabric8.kubernetes.client.KubernetesClient;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.Map;

@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class NetworkUtils {

    private final FreemarkerRenderer freemarkerRenderer;

    public void prepareNetworkPolicies(KubernetesTarget target, KubernetesClient kubernetesClient, Map<String, Object> root, String namespace) {

        // Shoud we use the internal API server?
        if (target.getMetadata() != null &&
                Boolean.valueOf(target.getMetadata().any().getOrDefault("use-custom-api-server", "false").toString())) {
            log.info("Using internal kube-api as API Server for client {}", kubernetesClient.getConfiguration().getMasterUrl());

            EndpointSubset endpoint = kubernetesClient.endpoints().inNamespace("default").withName("kubernetes").get().getSubsets().get(0);
            root.put("apiserver", Map.of(
                            "ip", endpoint.getAddresses().get(0).getIp() + "/32",
                            "ip_raw", endpoint.getAddresses().get(0).getIp(),
                            "protocol", endpoint.getPorts().get(0).getProtocol(),
                            "port", endpoint.getPorts().get(0).getPort()
                    )
            );
        } else {
            // Or use the master url as API server?
            Boolean useMasterUrlAsApiServer = target.getMetadata() == null ||
                    (target.getMetadata() != null && Boolean.valueOf(target.getMetadata().any().getOrDefault("use-master-url-as-api-server", "true").toString()));

            if (useMasterUrlAsApiServer) {
                log.info("Using master Url as API Server for client {}", kubernetesClient.getConfiguration().getMasterUrl());

                URI masterUrl = URI.create(kubernetesClient.getConfiguration().getMasterUrl());
                try {
                    InetAddress address = InetAddress.getByName(masterUrl.getHost());

                    root.put("apiserver", Map.of(
                                    "ip", address.getHostAddress() + "/32",
                                    "ip_raw", address.getHostAddress(),
                                    "protocol", "TCP",
                                    "port", masterUrl.getPort()
                            )
                    );
                } catch (UnknownHostException e) {
                    throw new RuntimeException(e);
                }
            } else {
                // Or use a custom API server
                log.info("Using custom API Server for client {}", kubernetesClient.getConfiguration().getMasterUrl());

                String ip = target.getMetadata().any().get("custom-api-server-ip").toString();
                Integer port = Integer.valueOf(target.getMetadata().any().get("custom-api-server-port").toString());

                root.put("apiserver", Map.of(
                                "ip", ip + "/32",
                                "ip_raw", ip,
                                "protocol", "TCP",
                                "port", port
                        )
                );
            }
        }

        // network policies
//        NetworkPolicy networkPolicyDefault = kubernetesClient.network().networkPolicies().inNamespace(namespace)
//                .load(this.freemarkerRenderer.renderFromTemplate("network-policies-default.yaml.ftl", root))
//                .item();
//        kubernetesClient.network().networkPolicies().inNamespace(namespace).resource(networkPolicyDefault).createOrReplace();
//
//        NetworkPolicy networkPolicyEgressWhiteList = kubernetesClient.network().networkPolicies().inNamespace(namespace)
//                .load(this.freemarkerRenderer.renderFromTemplate("network-policies-egress-whitelist.yaml.ftl", root))
//                .item();
//        kubernetesClient.network().networkPolicies().inNamespace(namespace).resource(networkPolicyEgressWhiteList).createOrReplace();
    }
}
