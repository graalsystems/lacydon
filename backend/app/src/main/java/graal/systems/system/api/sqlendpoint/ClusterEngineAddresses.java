package graal.systems.system.api.sqlendpoint;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Utils;
import graal.systems.core.net.DestinationPolicy;
import graal.systems.k8s.NamespaceUtils;
import graal.systems.system.DataWarehouse;
import graal.systems.system.DataWarehouseEngines;
import graal.systems.system.ManagedDataWarehouseOptions;

import java.net.URI;

/**
 * The same rule as graal-api's own queries: only {@code dw-<sig40 of this warehouse>.<namespace>.svc}, in a namespace
 * that is neither the platform's, nor that of the runs, nor the cluster's.
 */
class ClusterEngineAddresses implements SqlEngineAddresses {

    private final NamespaceUtils namespaces;

    ClusterEngineAddresses(NamespaceUtils namespaces) {
        this.namespaces = namespaces;
    }

    @Override
    public Address of(DataWarehouse warehouse) {
        if (!(warehouse.getOptions() instanceof ManagedDataWarehouseOptions options) || options.getTlsCertificate() == null
                || options.getTlsCertificate().isBlank()) {
            throw new IllegalStateException("the engine of this data warehouse has no certificate");
        }
        DestinationPolicy policy = DestinationPolicy.managed("dw-" + Utils.sig40(warehouse.getId()), this::forbidden);
        int port = options.getPort() == null ? DataWarehouseEngines.DEDICATED_HTTPS_PORT : options.getPort();
        return new Address(URI.create("https://" + policy.check(options.getHost()) + ":" + port), options.getTlsCertificate());
    }

    private boolean forbidden(String namespace) {
        if (this.namespaces == null) {
            return namespace.startsWith("kube-");
        }
        return this.namespaces.isPlatformOrSystemNamespace(namespace) || this.namespaces.isRunNamespace(namespace);
    }
}
