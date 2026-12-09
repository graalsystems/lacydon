package graal.systems.system.adapter;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.system.ManagedKdc;
import graal.systems.system.ManagedKdcPrincipal;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.List;

/**
 * The managed KDC of a tenant in its cluster (lot KG1): a Deployment, its NetworkPolicy, the Secret of its root key and a
 * Service, in the namespace of a trusted infrastructure PRIVATE to the tenant.
 */
public interface ManagedKdcSchedulerAdapter {

    /** {@code null} when a KDC can be deployed, otherwise why not (the 501 {@code kerberos.kdc}). */
    String unavailable();

    /** Refuses BEFORE any secret and any row (infrastructure, namespace, network policies), then sets the host. */
    Mono<Void> prepare(Tenant tenant, ManagedKdc kdc);

    /** Creates the objects; {@code root} (64 hex) only reaches the Secret of the namespace. */
    Mono<Void> create(Tenant tenant, ManagedKdc kdc, String root, List<ManagedKdcPrincipal> principals);

    /** The new list of principals: a patch of the Deployment (rolling update, no outage), never a Secret patched. */
    Mono<Void> updatePrincipals(Tenant tenant, ManagedKdc kdc, List<ManagedKdcPrincipal> principals);

    /** True once the pods serving exactly {@code principals} are ready and no older pod remains; false at the deadline. */
    Mono<Boolean> awaitPrincipals(Tenant tenant, ManagedKdc kdc, List<ManagedKdcPrincipal> principals, Duration timeout);

    /** Removes every object (by name). */
    Mono<Void> delete(Tenant tenant, ManagedKdc kdc);

    /** Sets {@code host} from the infrastructure only (no call to the cluster); empty if the infrastructure is refused. */
    Mono<ManagedKdc> locate(Tenant tenant, ManagedKdc kdc);

    /** Sets {@code state} and {@code host} from the cluster. */
    Mono<ManagedKdc> describe(Tenant tenant, ManagedKdc kdc);

    /** Where graal-api reaches the KDC over TCP (lot KG2c): computed by graal, never taken from a request. */
    record KdcAddress(String host, int port) {
    }

    /**
     * The address the KKDCP relay connects to (lot KG2c): the Service of THIS KDC, computed from its id and the namespace of
     * its infrastructure (the rule of its creation applied again), on graal-api's own cluster; empty otherwise.
     */
    default Mono<KdcAddress> relayAddress(Tenant tenant, ManagedKdc kdc) {
        return locate(tenant, kdc).filter(k -> k.getHost() != null).map(k -> new KdcAddress(k.getHost(), ManagedKdc.PORT));
    }
}
