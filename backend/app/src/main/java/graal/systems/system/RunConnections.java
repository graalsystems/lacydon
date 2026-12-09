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
 * Les connexions d'un projet qu'un job cite ({@link Options#getConnections()}), et ce qu'elles
 * demandent à la NetworkPolicy du run (lot L1, ADR 0083 §2 ; ADR 0071 §4, 2026-10-21).
 *
 * <p>Trois sortes de destination, jamais d'autre :</p>
 * <ul>
 *   <li>un hôte de service du cluster {@code <svc>.<ns>.svc[.cluster.local]} : une règle
 *       {@code namespaceSelector} + port (pas d'{@code ipBlock} : l'IP d'un Service est traduite avant
 *       la politique) ; le locataire destinataire consent par sa moitié d'ingress ;</li>
 *   <li>une connexion {@code http} : son FQDN exact, 443/TCP, par une CiliumNetworkPolicy du run — sans
 *       Cilium, {@code feature_disabled} {@value #FQDN_FEATURE}, jamais un repli en /32 (IP de CDN
 *       partagées). Exception (2026-10-21) : une API servie DANS le cluster ({@code http(s)://<svc>.<ns>.svc[:port]},
 *       les bouchons d'API d'un client sur dev par exemple) suit la règle des services du cluster, sans Cilium ;</li>
 *   <li>tout autre hôte ({@code hôte:port}) : les /32 résolus au lancement ({@code LowCodeEgress}).</li>
 * </ul>
 *
 * <p>Une connexion {@code http} qui porte une {@code address} (2026-10-27) est ÉPINGLÉE : ni FQDN ni DNS, le pod du
 * run reçoit {@code hostAliases} (nom de {@code base_url} → adresse) et sa NetworkPolicy un egress /32 sur le port
 * de {@code base_url} ({@link Pinned}). Elle ne demande pas Cilium.</p>
 */
public final class RunConnections {

    public static final String FQDN_FEATURE = "run-egress/fqdn";
    /** Au-delà, refus : chaque connexion ouvre une règle de plus dans une policy qui doit rester lisible. */
    public static final int MAX = 16;

    private static final Pattern CLUSTER_HOST = Pattern.compile("^([a-z0-9]([a-z0-9-]*[a-z0-9])?)\\.([a-z0-9]([a-z0-9-]*[a-z0-9])?)\\.svc(\\.cluster\\.local)?$");
    private static final Pattern FQDN = Pattern.compile("^([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z]{2,63}$");

    private RunConnections() {
    }

    /**
     * Ce qu'un run ouvre : {@code hostPorts} ({@code hôte:port}, hors cluster), {@code clusterPorts}
     * ({@code ns:port}) et {@code fqdns} (noms exacts, 443/TCP).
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

    /** Une connexion {@code http} épinglée : son nom, l'adresse où le joindre, le port de {@code base_url}. */
    public record Pinned(String host, String address, int port) {
    }

    /** Les connexions du projet que ces ids désignent ; 400 {@code RUN_CONNECTION_INVALID} sur un id inconnu. */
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
                // ADR 0114, lot K2 (PR 3) : une identité que la lecture du run n'a pas pu projeter (introuvable, d'un autre
                // projet, realm sans KDC, jetons de délégation hors hdfs) — un refus NOMMÉ avant tout effet, jamais un run parti en
                // authentification simple. (Identité `managed` sans KDC géré : KERBEROS_KDC_NOT_FOUND au lancement.)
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
     * ADR 0114, lot K2 (PR 3) : un run porte UNE identité Kerberos. Explicite ({@code kerberos_identity_id}) : une seule
     * identité désignée par les connexions citées ; mélangée à une identité implicite (une connexion d'avant,
     * {@code kerberos_principal} ou {@code kerberos_managed}) : 400 qui dit de CONVERTIR — même si les deux nomment le même
     * principal, le run n'a qu'une source de clé. (Deux identités implicites différentes : refus de
     * {@code KerberosConnections} au lancement, inchangé.)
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

    /** {@code feature_disabled} ({@value #FQDN_FEATURE}) si une connexion {@code http} est citée sans Cilium. */
    public static void requireFqdnSupport(List<DataConnection> connections, boolean cilium) {
        if (!cilium && connections.stream().anyMatch(c -> DataConnection.HTTP.equals(c.getType()) && !isClusterHttp(c) && !isPinned(c)
                || c.oauth() && !isClusterTokenUrl(c))) {
            throw new FeatureDisabledException(FQDN_FEATURE);
        }
    }

    /** Vrai pour une connexion {@code http} dont l'hôte est un service du cluster : elle ouvre une règle de namespace, pas de FQDN. */
    /** Vrai si le point de jeton d'une connexion OAuth (ADR 0112) est un service du cluster. */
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

    /** Vrai pour une connexion {@code http} qui porte une adresse épinglée. */
    public static boolean isPinned(DataConnection c) {
        return DataConnection.HTTP.equals(c.getType()) && c.getAddress() != null && !c.getAddress().isBlank();
    }

    /** Vrai pour {@code <svc>.<ns>.svc[.cluster.local]}. */
    public static boolean isClusterHost(String host) {
        return host != null && CLUSTER_HOST.matcher(host.toLowerCase(Locale.ROOT)).matches();
    }

    /** Le namespace d'un hôte de service du cluster. */
    public static String namespaceOf(String host) {
        Matcher m = CLUSTER_HOST.matcher(host.toLowerCase(Locale.ROOT));
        if (!m.matches()) {
            throw new IllegalArgumentException(host + " n'est pas un hôte de service du cluster");
        }
        return m.group(3);
    }

    /** Sépare une destination {@code hôte:port} déjà canonique. */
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
     * {@code [{namespace, ports}]} pour le gabarit, depuis des {@code ns:port}. Refus nommés : les
     * namespaces {@code kube-*} et ceux de la plateforme, d'exécution ou d'ingress ({@code forbidden}) — un
     * run n'y a rien à joindre par une connexion de projet.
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
     * Les destinations de ces connexions. Refus nommés (400 {@code RUN_CONNECTION_INVALID}) : une
     * connexion {@code http} dont l'URL n'est pas {@code https://<fqdn exact>} sur 443 (l'adresse IP, le
     * joker et les autres ports n'ont pas de règle FQDN), un hôte de service hors forme.
     */
    /** Les ports d'un datanode qu'un run joint : HTTP (WebHDFS, après la redirection) et transfert de blocs (RPC). */
    static final List<Integer> HDFS_DATANODE_PORTS = List.of(9864, 9866);
    /** Le port d'un KDC sans port explicite. */
    static final int KDC_PORT = 88;

    public static Destinations of(List<DataConnection> connections) {
        Set<String> hostPorts = new LinkedHashSet<>();
        Set<String> realmKdcs = new LinkedHashSet<>();
        Set<String> fqdns = new LinkedHashSet<>();
        List<Pinned> pinned = new ArrayList<>();
        for (DataConnection c : connections) {
            // ADR 0112 : le point de jeton d'un mode OAuth s'ouvre comme base_url — nom exact en 443, ou service du cluster.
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
                // ADR 0105, lot H1 : les datanodes DÉCLARÉS (HTTP 9864 pour WebHDFS, transfert 9866 pour le RPC).
                for (String datanode : c.getDatanodes() == null ? List.<String>of() : c.getDatanodes()) {
                    for (int port : HDFS_DATANODE_PORTS) {
                        hostPorts.add(datanode + ":" + port);
                    }
                }
            }
            // Les KDC d'une connexion kerbérisée, hdfs ou métastore Hive (TCP seulement : le krb5.conf du run pose
            // udp_preference_limit = 1).
            // Le KDC GÉRÉ (lot KG1) n'est pas une destination générique : son egress vise SES pods sur le port du
            // conteneur (8888, la NetworkPolicy se lit après la traduction du Service), même dans le namespace
            // d'exécution, par la règle que pose KerberosConnections.Resolved#egress.
            // ADR 0114, lot K2 (PR 3) : les KDC d'un realm DÉCLARÉ (realm d'une identité explicite, realm d'un principal de
            // service) sont une destination à part (`realmKdcs`) : résolus au lancement sous la politique de destination
            // (`KerberosRealmEgress` : jamais boucle locale, lien local, adresse privée hors `allowed-cidrs`). Les KDC
            // d'une connexion d'avant (`kerberos_kdcs`) gardent leur chemin. Le realm du KDC GÉRÉ : sa règle à lui.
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

    /** {@code hôte:port} d'un KDC ({@value #KDC_PORT} sans port). */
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
