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
 * Où graal-api a le droit de se connecter LUI-MÊME quand un utilisateur lui donne un hôte : entrepôt
 * externe (revue sécurité du 2026-10-02, point 3, {@code ExternalJdbc}) et, depuis le lot L07
 * (2026-10-10), test et inspection d'une connexion de données (base, SFTP, API REST, HDFS).
 *
 * <p>Refusés : les noms internes ({@code localhost}, {@code *.svc}, {@code *.cluster.local},
 * {@code *.localhost}) puis CHAQUE adresse résolue interdite par {@link #isForbidden} (boucle locale,
 * lien local dont les métadonnées du nuage, RFC 1918, CGNAT, ULA, multicast, IPv4 embarquée…).</p>
 *
 * <p><b>L'exception réservée à l'exploitant.</b> Une ETI ou une administration a ses bases sur des
 * adresses privées : la règle par défaut les refuse toutes, ce qui est juste pour une plateforme
 * partagée et faux pour une installation sur site. {@code allowedCidrs}
 * ({@code graal.connections.allowed-cidrs}, VIDE par défaut, donc fermé) ouvre des plages
 * précises — jamais la boucle locale, le lien local ni l'adresse non spécifiée, même listés. C'est un
 * geste d'exploitation, écrit dans la configuration, pas une option d'utilisateur.</p>
 *
 * <p><b>LIMITE CONNUE — rebinding DNS</b> : le nom est résolu ici, puis à nouveau par le client. La
 * défense qui fait foi reste la NetworkPolicy d'egress de graal-api.</p>
 */
public final class DestinationPolicy {

    /** La résolution de nom, remplaçable en test. */
    @FunctionalInterface
    public interface Resolver {
        InetAddress[] resolve(String host) throws UnknownHostException;
    }

    /** Refus d'un hôte : la raison est un texte FIXE, sans adresse résolue (rien à apprendre du réseau). */
    public static final class RefusedDestinationException extends RuntimeException {
        public RefusedDestinationException(String reason) {
            super(reason);
        }
    }

    public static final Resolver DNS = InetAddress::getAllByName;

    /** Aucune exception : la règle de la revue du 2026-10-02 telle quelle. */
    public static final DestinationPolicy STRICT = new DestinationPolicy(List.of());

    /** Nom d'hôte DNS : étiquettes alphanumériques et tirets, séparées par des points, sans point final. */
    public static final Pattern HOSTNAME = Pattern.compile(
            "^(?=.{1,253}$)[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?(?:\\.[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?)*$");
    private static final Pattern IPV6 = Pattern.compile("^\\[?([0-9A-Fa-f:.]+)]?$");
    private static final List<String> FORBIDDEN_SUFFIXES = List.of(".svc", ".svc.cluster.local", ".cluster.local", ".localhost");

    /** Entrepôt GÉRÉ (ADR 0100) : seul {@code <service>.<namespace>.svc} passe, voir {@link #checkClusterService}. */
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

    /** {@code a,b,c} (la forme d'une propriété Spring), vide = {@link #STRICT}. */
    public static DestinationPolicy of(String commaSeparatedCidrs) {
        if (commaSeparatedCidrs == null || commaSeparatedCidrs.isBlank()) {
            return STRICT;
        }
        return new DestinationPolicy(List.of(commaSeparatedCidrs.split(",")));
    }

    /**
     * Vrai pour une adresse dans l'une des plages {@code cidrs} ({@code adresse/longueur}, IPv4 ou IPv6 ; longueur de 8 au
     * moins) ; une plage illisible : {@link IllegalArgumentException}. Pour les plages qu'une exception d'
     * {@code allowed-cidrs} ne rouvre JAMAIS (les CIDR des pods et services du cluster, {@code KerberosKdcs}).
     */
    public static java.util.function.Predicate<InetAddress> ranges(List<String> cidrs) {
        List<Cidr> parsed = cidrs.stream().map(String::strip).filter(c -> !c.isEmpty()).map(Cidr::parse).toList();
        return address -> address != null && parsed.stream().anyMatch(c -> c.contains(address));
    }

    public boolean hasExceptions() {
        return !this.allowed.isEmpty();
    }

    /** L'hôte tel qu'il entre dans une URL (IPv6 entre crochets), ou {@link RefusedDestinationException}. */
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

    /** Un Service Kubernetes d'un entrepôt GÉRÉ : {@code <service>.<namespace>.svc}, rien d'autre. */
    private static final Pattern CLUSTER_SERVICE = Pattern.compile(
            "^[a-z0-9](?:[-a-z0-9]{0,61}[a-z0-9])?\\.[a-z0-9](?:[-a-z0-9]{0,61}[a-z0-9])?\\.svc$");

    /**
     * La destination d'un entrepôt GÉRÉ (ADR 0100) : graal-api l'a lui-même déployé dans le namespace d'une
     * infrastructure fiable, son hôte est posé par le serveur (jamais saisi) sous la forme exacte
     * {@code <service>.<namespace>.svc}. Seule cette forme passe, et l'adresse résolue (ClusterIP privée, donc
     * interdite par {@link #check}) ne doit être ni non spécifiée, ni boucle locale, ni lien local, ni multicast.
     * L'hôte d'un entrepôt EXTERNE ne passe jamais par ici.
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

    /** Une exception de l'exploitant ne rouvre JAMAIS la boucle locale, le lien local ni « toute adresse ». */
    /**
     * Vrai si cette adresse RÉSOLUE est permise (2026-11-04, ADR 0102) : ni interdite, ou dans une exception permise.
     * Pour qui épingle la connexion sur les adresses contrôlées (aucune seconde résolution).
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
     * Interdites : non spécifiée (0.0.0.0, ::), loopback (127/8, ::1), link-local (169.254/16,
     * fe80::/10), privées RFC 1918 (10/8, 172.16/12, 192.168/16), multicast, partagée CGNAT
     * (100.64/10, souvent l'espace des pods), 0/8 et 240/4, IPv6 ULA (fc00::/7), et l'IPv4
     * embarquée dans une IPv6 compatible ({@code ::a.b.c.d}) ou mappée ({@code ::ffff:a.b.c.d}) ;
     * NAT64 (64:ff9b::/96, 64:ff9b:1::/48), 6to4 (2002::/16) et Teredo (2001::/32).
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

    /** Une plage {@code adresse/longueur} (IPv4 ou IPv6). */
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
