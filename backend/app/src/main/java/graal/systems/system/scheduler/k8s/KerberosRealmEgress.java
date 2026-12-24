package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.net.DestinationPolicy;
import graal.systems.system.KerberosKdcs;
import lombok.extern.slf4j.Slf4j;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * ADR 0114, lot K2 (PR 3): the egress of a run to the KDCs of a realm DECLARED by the tenant
 * ({@code RunConnections.Destinations#realmKdcs}) — a destination the tenant chooses, hence the platform's
 * destination guards, stricter than those of a connection host from before (security review of #941, no. 2):
 *
 * <ol>
 *   <li>the FORM, re-read at launch ({@link KerberosKdcs#problem}): strict DNS name or IPv4, never a name of
 *   the cluster
 *       or of the host, never a disguised address ({@code 0x7f.1});</li>
 *   <li>the name RESOLVED here, and EVERY address put through graal-api's destination policy
 *       ({@link DestinationPolicy#allows}, {@code graal.connections.allowed-cidrs}): loopback, link-local
 *       (including {@code 169.254.169.254}), unspecified address, multicast always refused; private (RFC
 *       1918), CGNAT ({@code 100.64/10}, the pod space of many clusters), ULA, embedded IPv4 refused UNLESS a
 *       range opened by the operator — an operator action, never a tenant option;</li>
 *   <li>the run receives a {@code /32} (or {@code /128}) egress per resolved address, TCP on the KDC's port
 *   only (the
 *       run's {@code krb5.conf} is TCP only) — the rule of all connection hosts ({@code LowCodeEgress}), hence
 *       also its limit: an address changed during the run is not opened.</li>
 * </ol>
 *
 * <p>graal-api never talks to these KDCs (lot K4): it only resolves their name.</p>
 */
@Slf4j
final class KerberosRealmEgress {

    interface Resolver {
        InetAddress[] resolve(String host) throws UnknownHostException;
    }

    private KerberosRealmEgress() {
    }

    static List<Map<String, Object>> resolve(Set<String> realmKdcs, DestinationPolicy policy, Function<String, RuntimeException> refusal) {
        return resolve(realmKdcs, policy, KerberosKdcs.clusterAddresses(null), refusal, InetAddress::getAllByName);
    }

    static List<Map<String, Object>> resolve(Set<String> realmKdcs, DestinationPolicy policy, Function<String, RuntimeException> refusal,
                                             Resolver resolver) {
        return resolve(realmKdcs, policy, KerberosKdcs.clusterAddresses(null), refusal, resolver);
    }

    /** With the cluster CIDRs configured ({@code graal.kerberos.cluster-cidrs}, {@link KerberosKdcs#clusterAddresses}). */
    static List<Map<String, Object>> resolve(Set<String> realmKdcs, DestinationPolicy policy, Predicate<InetAddress> clusterAddress,
                                             Function<String, RuntimeException> refusal) {
        return resolve(realmKdcs, policy, clusterAddress, refusal, InetAddress::getAllByName);
    }

    /**
     * Security review of K2/K4 (2026-11-25, minor 4): the name is resolved as ABSOLUTE ({@code host.}, no
     * graal-api search domain), and an address of the cluster's pods or services ({@code clusterAddress}) is
     * refused EVEN if opened by {@code graal.connections.allowed-cidrs}.
     */
    static List<Map<String, Object>> resolve(Set<String> realmKdcs, DestinationPolicy policy, Predicate<InetAddress> clusterAddress,
                                             Function<String, RuntimeException> refusal, Resolver resolver) {
        List<Map<String, Object>> egress = new ArrayList<>();
        for (String kdc : realmKdcs) {
            String problem = KerberosKdcs.problem(kdc);
            if (problem != null) {
                throw refusal.apply("The KDC " + kdc + " of a declared Kerberos realm is refused: " + problem);
            }
            int colon = kdc.lastIndexOf(':');
            String host = kdc.substring(0, colon);
            int port = Integer.parseInt(kdc.substring(colon + 1));
            InetAddress[] addresses;
            try {
                addresses = resolver.resolve(KerberosKdcs.strictIpv4(host) || host.endsWith(".") ? host : host + ".");
            } catch (UnknownHostException e) {
                throw refusal.apply("The KDC " + kdc + " of a declared Kerberos realm does not resolve");
            }
            if (addresses == null || addresses.length == 0) {
                throw refusal.apply("The KDC " + kdc + " of a declared Kerberos realm does not resolve");
            }
            for (InetAddress address : addresses) {
                if (clusterAddress.test(address)) {
                    throw refusal.apply("The KDC " + kdc + " of a declared Kerberos realm resolves to a refused address of the cluster (pods or "
                            + "services, graal.kerberos.cluster-cidrs), refused even when graal.connections.allowed-cidrs opens it");
                }
                if (!policy.allows(address)) {
                    throw refusal.apply("The KDC " + kdc + " of a declared Kerberos realm resolves to a refused address (loopback, "
                            + "link-local, private or cluster address outside graal.connections.allowed-cidrs)");
                }
            }
            for (InetAddress address : addresses) {
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("cidr", address.getHostAddress() + (address instanceof Inet6Address ? "/128" : "/32"));
                entry.put("ports", List.of(port));
                egress.add(entry);
            }
            log.info("Egress (KDC of a declared realm) opened to {} ({} address(es), port {})", host, addresses.length, port);
        }
        return egress;
    }
}
