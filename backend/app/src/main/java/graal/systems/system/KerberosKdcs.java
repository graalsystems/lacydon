package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.net.DestinationPolicy;

import java.net.InetAddress;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * The SHAPE of a KDC ({@code host[:port]}) that a tenant declares (ADR 0114): a declared realm
 * ({@code /kerberos/realms}), and the {@code kerberos_kdcs} of an earlier connection for the
 * disguised-address rule
 * only. Check without DNS resolution; the authoritative defense remains the RESOLVED egress of the run
 * ({@code KerberosRealmEgress}, security review of #941, no. 2).
 *
 * <p>Disguised address: {@code 0x7f.1}, {@code 0x7f000001}, {@code 2130706433}, {@code 0xa9.0xfe.0xa9.0xfe}
 * pass the
 * grammar of a DNS name, and glibc's {@code getaddrinfo} reads them as addresses (loopback, node
 * metadata). A host whose LAST label is numeric or hexadecimal ({@value #NUMERIC_LABEL_RULE}) is refused
 * when it is not a strict IPv4: no top-level domain is numeric.</p>
 */
public final class KerberosKdcs {

    static final String NUMERIC_LABEL_RULE = "^(0x[0-9a-f]*|[0-9]+)$";
    private static final Pattern NUMERIC_LABEL = Pattern.compile(NUMERIC_LABEL_RULE, Pattern.CASE_INSENSITIVE);
    private static final Pattern IPV4 = Pattern.compile("^(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)(\\.(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)){3}$");
    /**
     * The cluster's and host's names, never the KDC of a declared realm; {@code .pod} since the K2/K4 review
     * (2026-11-25, minor 4): {@code a-b-c-d.<ns>.pod} is the name of a pod through the cluster search domains.
     */
    public static final List<String> CLUSTER_SUFFIXES = List.of(".svc", ".cluster.local", ".localhost", ".local", ".pod");

    /**
     * The default pod and service CIDRs of the cluster (K2/K4 review, minor 4): those of k3s and RKE2
     * ({@code 10.42.0.0/16} pods, {@code 10.43.0.0/16} services, and their dual-stack IPv6 counterparts). Another
     * cluster
     * (Cilium in {@code cluster-pool}, default {@code 10.0.0.0/8}; kubeadm, {@code 10.96.0.0/12} for services) is
     * set with {@code graal.kerberos.cluster-cidrs} — graal-api does not read those of the cluster (the Role has
     * no nodes).
     */
    public static final String DEFAULT_CLUSTER_CIDRS = "10.42.0.0/16,10.43.0.0/16,2001:cafe:42::/56,2001:cafe:43::/112";

    /**
     * The cluster addresses that the KDC of a declared realm NEVER targets, even when opened by
     * {@code graal.connections.allowed-cidrs}: {@code configured} ({@code a,b,c}); empty = {@link
     * #DEFAULT_CLUSTER_CIDRS};
     * {@code none} = none (operator action, test bench only: a KDC in the pods of the execution cluster).
     */
    public static java.util.function.Predicate<InetAddress> clusterAddresses(String configured) {
        String value = configured == null || configured.isBlank() ? DEFAULT_CLUSTER_CIDRS : configured.strip();
        if ("none".equalsIgnoreCase(value)) {
            return address -> false;
        }
        return DestinationPolicy.ranges(List.of(value.split(",")));
    }

    private KerberosKdcs() {
    }

    /** True if {@code host} is an IPv4 in strict dotted notation (four decimal numbers from 0 to 255). */
    public static boolean strictIpv4(String host) {
        return host != null && IPV4.matcher(host).matches();
    }

    /** True for an address DISGUISED as a name: last label numeric or hexadecimal, without being a strict IPv4. */
    public static boolean disguisedAddress(String host) {
        if (host == null || host.isEmpty() || strictIpv4(host)) {
            return false;
        }
        String h = host.endsWith(".") ? host.substring(0, host.length() - 1) : host;
        String last = h.substring(h.lastIndexOf('.') + 1);
        return NUMERIC_LABEL.matcher(last).matches();
    }

    /**
     * {@code null} if {@code entry} ({@code host[:port]}, already lowercase) is an acceptable KDC of a DECLARED
     * realm;
     * otherwise the reason, fixed text: a DNS name or a strict IPv4, a port from 1 to 65535, never {@code
     * localhost} or a
     * cluster name, never a disguised address, never loopback, link-local, unspecified address or multicast.
     */
    public static String problem(String entry) {
        String e = entry == null ? "" : entry.strip().toLowerCase(Locale.ROOT);
        String host = e;
        int colon = e.lastIndexOf(':');
        if (colon >= 0) {
            host = e.substring(0, colon);
            String port = e.substring(colon + 1);
            if (!port.matches("[1-9][0-9]{0,4}") || Integer.parseInt(port) > 65535) {
                return "kdcs entries must be host[:port], port from 1 to 65535";
            }
        }
        if (host.isEmpty() || !DestinationPolicy.HOSTNAME.matcher(host).matches()) {
            return "kdcs entries must be host[:port] (a DNS name or an IPv4 address)";
        }
        if (host.equals("localhost") || CLUSTER_SUFFIXES.stream().anyMatch(host::endsWith)) {
            return "kdcs entries cannot be a name of the cluster nor of the host (localhost, *.svc, *.cluster.local, *.local, *.pod)";
        }
        if (disguisedAddress(host)) {
            return "kdcs entries must be a DNS name or an IPv4 address in dotted decimal (a numeric or hexadecimal last label is an address in disguise)";
        }
        // K2/K4 review (minor 4): a short name (a single label) only makes sense through the search domains — those
        // of the cluster for a run (the namespace's {@code <service>}). A fully qualified name or a strict IPv4 only.
        String bare = host.endsWith(".") ? host.substring(0, host.length() - 1) : host;
        if (!strictIpv4(host) && !bare.contains(".")) {
            return "kdcs entries must be a fully qualified DNS name (at least two labels) or an IPv4 address: a short name resolves through the search domains of the cluster";
        }
        if (strictIpv4(host)) {
            InetAddress ip;
            try {
                ip = InetAddress.getByName(host); // a literal: no resolution
            } catch (java.net.UnknownHostException ex) {
                return "kdcs entries must be host[:port]";
            }
            if (ip.isLoopbackAddress() || ip.isLinkLocalAddress() || ip.isAnyLocalAddress() || ip.isMulticastAddress()) {
                return "kdcs entries cannot be a loopback, link-local, unspecified or multicast address";
            }
        }
        return null;
    }
}
