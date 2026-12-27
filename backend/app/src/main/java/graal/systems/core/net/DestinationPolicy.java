package graal.systems.core.net;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Where graal-api is allowed to connect ITSELF when a user gives it a host: external
 * warehouse (security review of 2026-10-02, point 3, {@code ExternalJdbc}) and, since lot L07
 * (2026-10-10), test and inspection of a data connection (database, SFTP, REST API, HDFS).
 *
 * <p>Refused: internal names ({@code localhost}, {@code *.svc}, {@code *.cluster.local},
 * {@code *.localhost}) then EVERY resolved address forbidden by {@link #isForbidden} (loopback,
 * link-local including cloud metadata, RFC 1918, CGNAT, ULA, multicast, embedded IPv4…).</p>
 *
 * <p><b>The exception reserved to the operator.</b> A mid-size company or a public administration has its
 * databases
 * on private addresses: the default rule refuses them all, which is right for a shared
 * platform and wrong for an on-premises installation. {@code allowedCidrs}
 * ({@code graal.connections.allowed-cidrs}, EMPTY by default, hence closed) opens precise
 * ranges — never the loopback, link-local or the unspecified address, even if listed. It is an
 * operations action, written in the configuration, not a user option.</p>
 *
 * <p><b>KNOWN LIMITATION — DNS rebinding</b>: the name is resolved here, then again by the client. The
 * defense that counts remains the egress NetworkPolicy of graal-api.</p>
 */
public final class DestinationPolicy {

    /** Name resolution, replaceable in tests. */
    @FunctionalInterface
    public interface Resolver {
        InetAddress[] resolve(String host) throws UnknownHostException;
    }

    /** Refusal of a host: the reason is a FIXED text, with no resolved address (nothing to learn about the network). */
    public static final class RefusedDestinationException extends RuntimeException {
        public RefusedDestinationException(String reason) {
            super(reason);
        }
    }

    public static final Resolver DNS = InetAddress::getAllByName;

    /** No exception: the rule of the review of 2026-10-02 as is. */
    public static final DestinationPolicy STRICT = new DestinationPolicy(List.of());

    /** DNS host name: alphanumeric labels and hyphens, separated by dots, without a trailing dot. */
    public static final Pattern HOSTNAME = Pattern.compile(
            "^(?=.{1,253}$)[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?(?:\\.[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?)*$");
    private static final Pattern IPV6 = Pattern.compile("^\\[?([0-9A-Fa-f:.]+)]?$");
    private static final List<String> FORBIDDEN_SUFFIXES = List.of(".svc", ".svc.cluster.local", ".cluster.local", ".localhost");

    /** MANAGED warehouse (ADR 0100): only {@code <service>.<namespace>.svc} passes, see {@link #checkClusterService}. */
    public static final DestinationPolicy MANAGED = new DestinationPolicy(List.of(), true);

    private final List<Cidr> allowed;
    private final boolean clusterService;
    /** Managed warehouse bound to ONE service name (null: any), and the namespaces it can never be in. */
    private String requiredService;
    private java.util.function.Predicate<String> forbiddenNamespace = n -> false;

    /**
     * A managed warehouse (ADR 0100) bound to its own service: the host must be exactly {@code <service>.<ns>.svc},
     * with {@code <ns>} not forbidden (platform namespace, graal-run, kube-*). A stored host edited to point at another
     * service or namespace is refused.
     */
    public static DestinationPolicy managed(String service, java.util.function.Predicate<String> forbiddenNamespace) {
        DestinationPolicy policy = new DestinationPolicy(List.of(), true);
        policy.requiredService = service;
        policy.forbiddenNamespace = forbiddenNamespace == null ? n -> false : forbiddenNamespace;
        return policy;
    }

    private DestinationPolicy(List<String> allowedCidrs, boolean clusterService) {
        this.clusterService = clusterService;
        List<Cidr> parsed = new ArrayList<>();
        for (String raw : allowedCidrs == null ? List.<String>of() : allowedCidrs) {
            if (raw != null && !raw.isBlank()) {
                parsed.add(Cidr.parse(raw.strip()));
            }
        }
        this.allowed = List.copyOf(parsed);
    }

    public DestinationPolicy(List<String> allowedCidrs) {
        this(allowedCidrs, false);
    }

    /** {@code a,b,c} (the form of a Spring property), empty = {@link #STRICT}. */
    public static DestinationPolicy of(String commaSeparatedCidrs) {
        if (commaSeparatedCidrs == null || commaSeparatedCidrs.isBlank()) {
            return STRICT;
        }
        return new DestinationPolicy(List.of(commaSeparatedCidrs.split(",")));
    }

    /**
     * True for an address in one of the {@code cidrs} ranges ({@code address/length}, IPv4 or IPv6; length of at
     * least 8); an unreadable range: {@link IllegalArgumentException}. For the ranges that an exception of
     * {@code allowed-cidrs} NEVER reopens (the CIDRs of the cluster's pods and services, {@code KerberosKdcs}).
     */
    public static java.util.function.Predicate<InetAddress> ranges(List<String> cidrs) {
        List<Cidr> parsed = cidrs.stream().map(String::strip).filter(c -> !c.isEmpty()).map(Cidr::parse).toList();
        return address -> address != null && parsed.stream().anyMatch(c -> c.contains(address));
    }

    public boolean hasExceptions() {
        return !this.allowed.isEmpty();
    }

    /** The host as it goes into a URL (IPv6 between brackets), or {@link RefusedDestinationException}. */
    public String check(String raw) {
        return check(raw, DNS);
    }

    public String check(String raw, Resolver resolver) {
        if (this.clusterService) {
            String host = checkClusterService(raw, resolver);
            if (this.requiredService != null) {
                String[] labels = host.split("\\.");
                if (!this.requiredService.equals(labels[0]) || this.forbiddenNamespace.test(labels[1])) {
                    throw new RefusedDestinationException("host is not allowed");
                }
            }
            return host;
        }
        if (raw == null || raw.isBlank()) {
            throw new RefusedDestinationException("host is required");
        }
        String host = raw.strip();
        String literal;
        Matcher v6 = IPV6.matcher(host);
        if (host.indexOf(':') >= 0 && v6.matches()) {
            host = v6.group(1);
            literal = "[" + host + "]";
        } else if (HOSTNAME.matcher(host).matches()) {
            literal = host;
            String lower = host.toLowerCase(Locale.ROOT);
            if (lower.equals("localhost") || FORBIDDEN_SUFFIXES.stream().anyMatch(lower::endsWith)) {
                throw new RefusedDestinationException("host is not allowed");
            }
        } else {
            throw new RefusedDestinationException("host is malformed");
        }
        InetAddress[] addresses;
        try {
            addresses = resolver.resolve(host);
        } catch (UnknownHostException e) {
            throw new RefusedDestinationException("host cannot be resolved");
        }
        if (addresses == null || addresses.length == 0) {
            throw new RefusedDestinationException("host cannot be resolved");
        }
        for (InetAddress address : addresses) {
            if (isForbidden(address) && !isAllowedException(address)) {
                throw new RefusedDestinationException("host is not allowed");
            }
        }
        return literal;
    }

    /**
     * The addresses of {@code host}, resolved ONCE, or {@link UnknownHostException} when the rule refuses it. For a
     * client that goes where a server tells it to (Oracle, Kafka) and asks for the address of each host it is about to
     * dial: what was checked is what it connects to.
     */
    public InetAddress[] addresses(String host, Resolver resolver) throws UnknownHostException {
        InetAddress[][] resolved = new InetAddress[1][];
        try {
            check(host, name -> resolved[0] = resolver.resolve(name));
        } catch (RefusedDestinationException e) {
            throw new UnknownHostException(e.getMessage());
        }
        return resolved[0];
    }

    /** A Kubernetes Service of a MANAGED warehouse: {@code <service>.<namespace>.svc}, nothing else. */
    private static final Pattern CLUSTER_SERVICE = Pattern.compile(
            "^[a-z0-9](?:[-a-z0-9]{0,61}[a-z0-9])?\\.[a-z0-9](?:[-a-z0-9]{0,61}[a-z0-9])?\\.svc$");

    /**
     * The destination of a MANAGED warehouse (ADR 0100): graal-api deployed it itself in the namespace of a
     * trusted infrastructure, its host is set by the server (never typed in) in the exact form
     * {@code <service>.<namespace>.svc}. Only this form passes, and the resolved address (a private ClusterIP, hence
     * forbidden by {@link #check}) must be neither unspecified, nor loopback, nor link-local, nor multicast.
     * The host of an EXTERNAL warehouse never goes through here.
     */
    public static String checkClusterService(String raw, Resolver resolver) {
        if (raw == null || !CLUSTER_SERVICE.matcher(raw.strip()).matches()) {
            throw new RefusedDestinationException("host is not allowed");
        }
        String host = raw.strip();
        InetAddress[] addresses;
        try {
            addresses = resolver.resolve(host);
        } catch (UnknownHostException e) {
            throw new RefusedDestinationException("host cannot be resolved");
        }
        if (addresses == null || addresses.length == 0) {
            throw new RefusedDestinationException("host cannot be resolved");
        }
        for (InetAddress address : addresses) {
            if (address.isAnyLocalAddress() || address.isLoopbackAddress() || address.isLinkLocalAddress()
                    || address.isMulticastAddress()) {
                throw new RefusedDestinationException("host is not allowed");
            }
        }
        return host;
    }

    /** An operator exception NEVER reopens the loopback, link-local or "any address". */
    /**
     * True if this RESOLVED address is allowed (2026-11-04, ADR 0102): either not forbidden, or in an allowed
     * exception.
     * For whoever pins the connection to the checked addresses (no second resolution).
     */
    public boolean allows(InetAddress address) {
        return !isForbidden(address) || isAllowedException(address);
    }

    boolean isAllowedException(InetAddress address) {
        if (address.isAnyLocalAddress() || address.isLoopbackAddress() || address.isLinkLocalAddress()) {
            return false;
        }
        return this.allowed.stream().anyMatch(c -> c.contains(address));
    }

    /**
     * Forbidden: unspecified (0.0.0.0, ::), loopback (127/8, ::1), link-local (169.254/16,
     * fe80::/10), private RFC 1918 (10/8, 172.16/12, 192.168/16), multicast, shared CGNAT
     * (100.64/10, often the pod space), 0/8 and 240/4, IPv6 ULA (fc00::/7), and IPv4
     * embedded in a compatible ({@code ::a.b.c.d}) or mapped ({@code ::ffff:a.b.c.d}) IPv6;
     * NAT64 (64:ff9b::/96, 64:ff9b:1::/48), 6to4 (2002::/16) and Teredo (2001::/32).
     */
    public static boolean isForbidden(InetAddress address) {
        if (address.isAnyLocalAddress() || address.isLoopbackAddress() || address.isLinkLocalAddress()
                || address.isSiteLocalAddress() || address.isMulticastAddress()) {
            return true;
        }
        byte[] b = address.getAddress();
        if (address instanceof Inet4Address) {
            int first = b[0] & 0xff;
            int second = b[1] & 0xff;
            return first == 0 || (first == 100 && second >= 64 && second <= 127) || first >= 240;
        }
        if (address instanceof Inet6Address) {
            if ((b[0] & 0xfe) == 0xfc) {
                return true;
            }
            int w0 = ((b[0] & 0xff) << 8) | (b[1] & 0xff);
            int w1 = ((b[2] & 0xff) << 8) | (b[3] & 0xff);
            int w2 = ((b[4] & 0xff) << 8) | (b[5] & 0xff);
            if ((w0 == 0x0064 && w1 == 0xff9b && (w2 == 0x0000 || w2 == 0x0001)) || w0 == 0x2002 || (w0 == 0x2001 && w1 == 0x0000)) {
                return true;
            }
            boolean zeroPrefix = true;
            for (int i = 0; i < 10; i++) {
                zeroPrefix &= b[i] == 0;
            }
            if (zeroPrefix && ((b[10] == 0 && b[11] == 0) || (b[10] == (byte) 0xff && b[11] == (byte) 0xff))) {
                try {
                    return isForbidden(InetAddress.getByAddress(new byte[]{b[12], b[13], b[14], b[15]}));
                } catch (UnknownHostException e) {
                    return true;
                }
            }
        }
        return false;
    }

    /** An {@code address/length} range (IPv4 or IPv6). */
    record Cidr(byte[] network, int prefix) {

        static Cidr parse(String raw) {
            int slash = raw.indexOf('/');
            String address = slash < 0 ? raw : raw.substring(0, slash);
            try {
                if (!address.matches("^[0-9A-Fa-f:.]+$")) {
                    throw new IllegalArgumentException("graal.connections.allowed-cidrs: not an address: " + raw);
                }
                byte[] bytes = InetAddress.getByName(address).getAddress();
                int prefix = slash < 0 ? bytes.length * 8 : Integer.parseInt(raw.substring(slash + 1));
                if (prefix < 8 || prefix > bytes.length * 8) {
                    throw new IllegalArgumentException("graal.connections.allowed-cidrs: prefix out of range (8.." + bytes.length * 8 + "): " + raw);
                }
                return new Cidr(bytes, prefix);
            } catch (UnknownHostException | NumberFormatException e) {
                throw new IllegalArgumentException("graal.connections.allowed-cidrs: invalid CIDR: " + raw, e);
            }
        }

        boolean contains(InetAddress address) {
            byte[] b = address.getAddress();
            if (b.length != this.network.length) {
                return false;
            }
            int full = this.prefix / 8;
            for (int i = 0; i < full; i++) {
                if (b[i] != this.network[i]) {
                    return false;
                }
            }
            int rest = this.prefix % 8;
            if (rest == 0) {
                return true;
            }
            int mask = (0xff << (8 - rest)) & 0xff;
            return (b[full] & mask) == (this.network[full] & mask);
        }
    }
}
