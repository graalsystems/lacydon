package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.FeatureDisabledException;

import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The connections of a project that a job cites ({@link Options#getConnections()}), and what they
 * ask of the run's NetworkPolicy (lot L1, ADR 0083 §2; ADR 0071 §4, 2026-10-21).
 *
 * <p>Three kinds of destination, never any other:</p>
 * <ul>
 *   <li>a cluster service host {@code <svc>.<ns>.svc[.cluster.local]}: a
 *       {@code namespaceSelector} + port rule (no {@code ipBlock}: a Service IP is translated before
 *       the policy); the destination tenant consents through its ingress half;</li>
 *   <li>an {@code http} connection: its exact FQDN, 443/TCP, through a CiliumNetworkPolicy of the run — without
 *       Cilium, {@code feature_disabled} {@value #FQDN_FEATURE}, never a /32 fallback (shared CDN
 *       IPs). Exception (2026-10-21): an API served INSIDE the cluster ({@code http(s)://<svc>.<ns>.svc[:port]},
 *       a customer's API mocks on dev for example) follows the cluster services rule, without Cilium;</li>
 *   <li>any other host ({@code host:port}): the /32s resolved at launch ({@code LowCodeEgress}).</li>
 * </ul>
 *
 * <p>An {@code http} connection that carries an {@code address} (2026-10-27) is PINNED: neither FQDN nor DNS,
 * the run's
 * pod receives {@code hostAliases} (name of {@code base_url} → address) and its NetworkPolicy a /32 egress on
 * the port
 * of {@code base_url} ({@link Pinned}). It does not require Cilium.</p>
 */
public final class RunConnections {

    public static final String FQDN_FEATURE = "run-egress/fqdn";
    /** Beyond this, refusal: each connection opens one more rule in a policy that must stay readable. */
    public static final int MAX = 16;

    private static final Pattern CLUSTER_HOST = Pattern.compile("^([a-z0-9]([a-z0-9-]*[a-z0-9])?)\\.([a-z0-9]([a-z0-9-]*[a-z0-9])?)\\.svc(\\.cluster\\.local)?$");
    private static final Pattern FQDN = Pattern.compile("^([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z]{2,63}$");

    private RunConnections() {
    }

    /**
     * What a run opens: {@code hostPorts} ({@code host:port}, outside the cluster), {@code clusterPorts}
     * ({@code ns:port}) and {@code fqdns} (exact names, 443/TCP).
     */
    public record Destinations(Set<String> hostPorts, Set<String> clusterPorts, Set<String> fqdns, List<Pinned> pinned,
                               Set<String> realmKdcs) {
        public static final Destinations NONE = new Destinations(Set.of(), Set.of(), Set.of(), List.of(), Set.of());

        public Destinations(Set<String> hostPorts, Set<String> clusterPorts, Set<String> fqdns, List<Pinned> pinned) {
            this(hostPorts, clusterPorts, fqdns, pinned, Set.of());
        }

        public Destinations {
            realmKdcs = realmKdcs == null ? Set.of() : java.util.Collections.unmodifiableSet(new LinkedHashSet<>(realmKdcs));
        }

        public boolean isEmpty() {
            return this.hostPorts.isEmpty() && this.clusterPorts.isEmpty() && this.fqdns.isEmpty() && this.pinned.isEmpty()
                    && this.realmKdcs.isEmpty();
        }
    }

    /** A pinned {@code http} connection: its name, the address at which to reach it, the port of {@code base_url}. */
    public record Pinned(String host, String address, int port) {
    }

    /** The project connections designated by these ids; 400 {@code RUN_CONNECTION_INVALID} on an unknown id. */
    public static List<DataConnection> select(List<String> ids, List<DataConnection> projectConnections, String projectId) {
        if (ids == null || ids.isEmpty()) {
            return List.of();
        }
        Set<String> wanted = new LinkedHashSet<>(ids);
        if (wanted.size() > MAX) {
            throw StandardErrorCodes.RUN_CONNECTION_INVALID.wrapAsException("A job references at most " + MAX + " connections, this one " + wanted.size());
        }
        List<DataConnection> selected = new ArrayList<>();
        for (String id : wanted) {
            DataConnection found = projectConnections.stream().filter(c -> id != null && id.equals(c.getId())).findFirst()
                    .orElseThrow(() -> StandardErrorCodes.RUN_CONNECTION_INVALID.wrapAsException(
                            "Connection " + id + " is not a data connection of project " + projectId + " (options.connections)"));
            if (found.designatesKerberosIdentity() && found.getKerberosProjection() == null && !found.managedKerberos()) {
                // ADR 0114, lot K2 (PR 3): an identity that reading the run could not project (not found, of another
                // project, realm without a KDC, delegation tokens outside hdfs) — an EXPLICIT refusal before any effect,
                // never a run
                // started with simple authentication. (A `managed` identity without a managed KDC: KERBEROS_KDC_NOT_FOUND at
                // launch.)
                throw StandardErrorCodes.RUN_CONNECTION_INVALID.wrapAsException("Connection " + id
                        + " designates a Kerberos identity (kerberos_identity_id) that a run cannot use: it is not an identity of project "
                        + projectId + " whose source a run serves (keytab, password, cluster-secret, managed; delegation tokens serve hdfs connections only)");
            }
            selected.add(found);
        }
        requireOneKerberosIdentity(selected);
        return selected;
    }

    /**
     * ADR 0114, lot K2 (PR 3): a run carries ONE Kerberos identity. Explicit ({@code kerberos_identity_id}): a single
     * identity designated by the cited connections; mixed with an implicit identity (an earlier connection,
     * {@code kerberos_principal} or {@code kerberos_managed}): 400 that says to CONVERT — even if both name the same
     * principal, the run has only one key source. (Two different implicit identities: refusal by
     * {@code KerberosConnections} at launch, unchanged.)
     */
    public static void requireOneKerberosIdentity(List<DataConnection> selected) {
        List<DataConnection> explicit = selected.stream().filter(DataConnection::designatesKerberosIdentity).toList();
        if (explicit.isEmpty()) {
            return;
        }
        List<String> implicit = selected.stream().filter(c -> !c.designatesKerberosIdentity() && (c.kerberos() || c.managedKerberos()))
                .map(DataConnection::getId).toList();
        if (!implicit.isEmpty()) {
            throw StandardErrorCodes.RUN_CONNECTION_INVALID.wrapAsException("A run carries one Kerberos identity: the connections "
                    + explicit.stream().map(DataConnection::getId).toList() + " designate one (kerberos_identity_id) and " + implicit
                    + " carry their own (kerberos_principal or kerberos_managed) — convert " + implicit
                    + " to the Kerberos identity of the project (kerberos_identity_id)");
        }
        Set<String> identities = new LinkedHashSet<>();
        explicit.forEach(c -> identities.add(c.getKerberosIdentityId()));
        if (identities.size() > 1) {
            throw StandardErrorCodes.RUN_CONNECTION_INVALID.wrapAsException("A run carries one Kerberos identity: the connections "
                    + explicit.stream().map(DataConnection::getId).toList() + " designate " + identities.size()
                    + " Kerberos identities (kerberos_identity_id) — cite connections of one identity per job");
        }
    }

    /** {@code feature_disabled} ({@value #FQDN_FEATURE}) if an {@code http} connection is cited without Cilium. */
    public static void requireFqdnSupport(List<DataConnection> connections, boolean cilium) {
        if (!cilium && connections.stream().anyMatch(c -> DataConnection.HTTP.equals(c.getType()) && !isClusterHttp(c) && !isPinned(c)
                || c.oauth() && !isClusterTokenUrl(c))) {
            throw new FeatureDisabledException(FQDN_FEATURE);
        }
    }

    /** True for an {@code http} connection whose host is a cluster service: it opens a namespace rule, not an FQDN one. */
    /** True if the token endpoint of an OAuth connection (ADR 0112) is a cluster service. */
    public static boolean isClusterTokenUrl(DataConnection c) {
        String d = c.tokenDestination();
        return d != null && isClusterHost(d.substring(0, d.lastIndexOf(':')));
    }

    public static boolean isClusterHttp(DataConnection c) {
        if (!DataConnection.HTTP.equals(c.getType()) || c.getBaseUrl() == null) {
            return false;
        }
        try {
            return isClusterHost(URI.create(c.getBaseUrl()).getHost());
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    /** True for an {@code http} connection that carries a pinned address. */
    public static boolean isPinned(DataConnection c) {
        return DataConnection.HTTP.equals(c.getType()) && c.getAddress() != null && !c.getAddress().isBlank();
    }

    /** True for {@code <svc>.<ns>.svc[.cluster.local]}. */
    public static boolean isClusterHost(String host) {
        return host != null && CLUSTER_HOST.matcher(host.toLowerCase(Locale.ROOT)).matches();
    }

    /** The namespace of a cluster service host. */
    public static String namespaceOf(String host) {
        Matcher m = CLUSTER_HOST.matcher(host.toLowerCase(Locale.ROOT));
        if (!m.matches()) {
            throw new IllegalArgumentException(host + " is not a cluster service host");
        }
        return m.group(3);
    }

    /** Splits an already canonical {@code host:port} destination. */
    public static Destinations classify(Set<String> hostPorts) {
        Set<String> outside = new LinkedHashSet<>();
        Set<String> cluster = new LinkedHashSet<>();
        for (String destination : hostPorts) {
            int colon = destination.lastIndexOf(':');
            String host = destination.substring(0, colon);
            if (isClusterHost(host)) {
                cluster.add(namespaceOf(host) + ":" + destination.substring(colon + 1));
            } else {
                outside.add(destination);
            }
        }
        return new Destinations(outside, cluster, Set.of(), List.of());
    }

    /**
     * {@code [{namespace, ports}]} for the template, from {@code ns:port} entries. Explicit refusals: the
     * {@code kube-*} namespaces and those of the platform, execution or ingress ({@code forbidden}) — a
     * run has nothing to reach there through a project connection.
     */
    public static List<java.util.Map<String, Object>> namespaceRules(Set<String> clusterPorts, java.util.Collection<String> forbidden) {
        java.util.Map<String, java.util.TreeSet<Integer>> byNamespace = new java.util.TreeMap<>();
        for (String entry : clusterPorts) {
            int colon = entry.lastIndexOf(':');
            String namespace = entry.substring(0, colon);
            if (namespace.startsWith("kube-") || (forbidden != null && forbidden.contains(namespace))) {
                throw StandardErrorCodes.RUN_CONNECTION_INVALID.wrapAsException("A run cannot open a connection to the namespace " + namespace + " (system, platform or execution namespace)");
            }
            byNamespace.computeIfAbsent(namespace, n -> new java.util.TreeSet<>()).add(Integer.parseInt(entry.substring(colon + 1)));
        }
        List<java.util.Map<String, Object>> rules = new ArrayList<>();
        byNamespace.forEach((namespace, ports) -> {
            java.util.Map<String, Object> rule = new java.util.LinkedHashMap<>();
            rule.put("namespace", namespace);
            rule.put("ports", List.copyOf(ports));
            rules.add(rule);
        });
        return rules;
    }

    /**
     * The destinations of these connections. Explicit refusals (400 {@code RUN_CONNECTION_INVALID}): an
     * {@code http} connection whose URL is not {@code https://<fqdn>} on 443 (IP addresses, wildcards
     * and other ports have no FQDN rule), a malformed service host.
     */
    /** The ports of a datanode that a run reaches: HTTP (WebHDFS, after the redirect) and block transfer (RPC). */
    static final List<Integer> HDFS_DATANODE_PORTS = List.of(9864, 9866);
    /** The port of a KDC without an explicit port. */
    static final int KDC_PORT = 88;

    public static Destinations of(List<DataConnection> connections) {
        Set<String> hostPorts = new LinkedHashSet<>();
        Set<String> realmKdcs = new LinkedHashSet<>();
        Set<String> fqdns = new LinkedHashSet<>();
        List<Pinned> pinned = new ArrayList<>();
        for (DataConnection c : connections) {
            // ADR 0112: the token endpoint of an OAuth mode opens like base_url — exact name on 443, or cluster service.
            if (c.oauth()) {
                if (isClusterTokenUrl(c)) {
                    hostPorts.add(c.tokenDestination());
                } else {
                    fqdns.add(tokenFqdn(c));
                }
            }
            if (isPinned(c) && !isClusterHttp(c)) {
                String destination = c.destination();
                int colon = destination == null ? -1 : destination.lastIndexOf(':');
                if (colon < 0) {
                    throw refused(c, "its base_url has no host");
                }
                pinned.add(new Pinned(destination.substring(0, colon), c.getAddress().strip(), Integer.parseInt(destination.substring(colon + 1))));
                continue;
            }
            if (DataConnection.HTTP.equals(c.getType()) && !isClusterHttp(c)) {
                fqdns.add(fqdn(c));
                continue;
            }
            String destination = c.destination();
            if (destination != null) {
                hostPorts.add(destination);
            }
            if (DataConnection.HDFS.equals(c.getType()) && c.getHost() != null) {
                hostPorts.add(c.getHost().strip().toLowerCase(Locale.ROOT) + ":" + (c.getRpcPort() == null ? 8020 : c.getRpcPort()));
                // ADR 0105, lot H1: the DECLARED datanodes (HTTP 9864 for WebHDFS, transfer 9866 for RPC).
                for (String datanode : c.getDatanodes() == null ? List.<String>of() : c.getDatanodes()) {
                    for (int port : HDFS_DATANODE_PORTS) {
                        hostPorts.add(datanode + ":" + port);
                    }
                }
            }
            // The KDCs of a kerberized connection, hdfs or Hive metastore (TCP only: the run's krb5.conf sets
            // udp_preference_limit = 1).
            // The MANAGED KDC (lot KG1) is not a generic destination: its egress targets ITS pods on the container
            // port (8888, the NetworkPolicy is read after the Service translation), even in the execution
            // namespace, through the rule that KerberosConnections.Resolved#egress sets.
            // ADR 0114, lot K2 (PR 3): the KDCs of a DECLARED realm (realm of an explicit identity, realm of a service
            // principal) are a separate destination (`realmKdcs`): resolved at launch under the destination policy
            // (`KerberosRealmEgress`: never loopback, link-local, private address outside `allowed-cidrs`). The KDCs
            // of an earlier connection (`kerberos_kdcs`) keep their path. The realm of the MANAGED KDC: its own rule.
            KerberosProjection projection = c.getKerberosProjection();
            if (c.kerberos() && !c.managedKerberos()) {
                Set<String> target = projection != null && projection.explicit() && projection.realm() != null && !projection.realm().isManaged()
                        ? realmKdcs : hostPorts;
                for (String kdc : c.getKerberosKdcs()) {
                    target.add(kdcHostPort(kdc));
                }
            }
            if (projection != null) {
                for (KerberosRealm realm : projection.serviceRealms()) {
                    if (!realm.isManaged() && realm.getKdcs() != null) {
                        realm.getKdcs().forEach(kdc -> realmKdcs.add(kdcHostPort(kdc)));
                    }
                }
            }
        }
        Destinations classified = classify(hostPorts);
        return new Destinations(classified.hostPorts(), classified.clusterPorts(), fqdns, List.copyOf(pinned), realmKdcs);
    }

    /** {@code host:port} of a KDC ({@value #KDC_PORT} without a port). */
    static String kdcHostPort(String kdc) {
        return kdc.contains(":") ? kdc : kdc + ":" + KDC_PORT;
    }

    private static String fqdn(DataConnection c) {
        URI uri;
        try {
            uri = URI.create(c.getBaseUrl() == null ? "" : c.getBaseUrl());
        } catch (IllegalArgumentException e) {
            throw refused(c, "its base_url is not a URL");
        }
        String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
        if (!"https".equalsIgnoreCase(uri.getScheme()) || (uri.getPort() > 0 && uri.getPort() != 443)) {
            throw refused(c, "a run opens https on 443/TCP only");
        }
        if (!FQDN.matcher(host).matches() || host.contains("*")) {
            throw refused(c, "its host is not an exact domain name (no IP address, no wildcard)");
        }
        return host;
    }

    private static String tokenFqdn(DataConnection c) {
        URI uri;
        try {
            uri = URI.create(c.getTokenUrl() == null ? "" : c.getTokenUrl());
        } catch (IllegalArgumentException e) {
            throw refused(c, "its token_url is not a URL");
        }
        String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
        if (!"https".equalsIgnoreCase(uri.getScheme()) || (uri.getPort() > 0 && uri.getPort() != 443)) {
            throw refused(c, "a run reaches a token_url in https on 443/TCP only");
        }
        if (!FQDN.matcher(host).matches() || host.contains("*")) {
            throw refused(c, "the host of its token_url is not an exact domain name (no IP address, no wildcard)");
        }
        return host;
    }

    private static RuntimeException refused(DataConnection c, String reason) {
        return StandardErrorCodes.RUN_CONNECTION_INVALID.wrapAsException("Connection " + c.getId() + " cannot be opened by a run: " + reason);
    }
}
