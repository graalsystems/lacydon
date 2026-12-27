package graal.systems.app.connections;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.net.DestinationPolicy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.List;

/** Tells {@link DestinationPolicy} at startup which addresses are those of the cluster's pods and services. */
@Slf4j
@Component
class ClusterRanges {

    ClusterRanges(@Value("${graal.kerberos.cluster-cidrs:}") String cluster, @Value("${graal.connections.allowed-cidrs:}") String allowed) {
        DestinationPolicy.cluster(cluster);
        List<String> wider = DestinationPolicy.of(allowed).widerThanTheCluster();
        if (!wider.isEmpty()) {
            log.warn("graal.connections.allowed-cidrs: {} does not open the pods and services of the cluster ({}); to open them, write "
                    + "their own range too", wider, cluster.isBlank() ? DestinationPolicy.DEFAULT_CLUSTER_CIDRS : cluster);
        }
    }
}
