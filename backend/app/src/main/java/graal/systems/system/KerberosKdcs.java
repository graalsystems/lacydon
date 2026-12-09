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
 * La FORME d'un KDC ({@code hôte[:port]}) qu'un locataire déclare (ADR 0114) : un realm déclaré
 * ({@code /kerberos/realms}), et les {@code kerberos_kdcs} d'une connexion d'avant pour la seule règle des adresses
 * déguisées. Contrôle sans résolution DNS ; la défense qui fait foi reste la sortie RÉSOLUE du run
 * ({@code KerberosRealmEgress}, revue sécurité de #941, n° 2).
 *
 * <p>Adresse déguisée : {@code 0x7f.1}, {@code 0x7f000001}, {@code 2130706433}, {@code 0xa9.0xfe.0xa9.0xfe} passent la
 * grammaire d'un nom DNS, et {@code getaddrinfo} de glibc les lit comme des adresses (boucle locale, métadonnées du
 * nœud). Un hôte dont la DERNIÈRE étiquette est numérique ou hexadécimale ({@value #NUMERIC_LABEL_RULE}) est refusé
 * quand ce n'est pas une IPv4 stricte : aucun domaine de premier niveau n'est numérique.</p>
 */
public final class KerberosKdcs {

    static final String NUMERIC_LABEL_RULE = "^(0x[0-9a-f]*|[0-9]+)$";
    private static final Pattern NUMERIC_LABEL = Pattern.compile(NUMERIC_LABEL_RULE, Pattern.CASE_INSENSITIVE);
    private static final Pattern IPV4 = Pattern.compile("^(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)(\\.(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)){3}$");
    /**
     * Les noms du cluster et de l'hôte, jamais le KDC d'un realm déclaré ; {@code .pod} depuis la revue de K2/K4
     * (2026-11-25, mineur 4) : {@code a-b-c-d.<ns>.pod} est le nom d'un pod par les domaines de recherche du cluster.
     */
    public static final List<String> CLUSTER_SUFFIXES = List.of(".svc", ".cluster.local", ".localhost", ".local", ".pod");

    /**
     * Les CIDR des pods et des services du cluster par défaut (revue K2/K4, mineur 4) : ceux de k3s et RKE2
     * ({@code 10.42.0.0/16} pods, {@code 10.43.0.0/16} services, et leurs pendants IPv6 en double pile). Un autre cluster
     * (Cilium en {@code cluster-pool}, défaut {@code 10.0.0.0/8} ; kubeadm, {@code 10.96.0.0/12} pour les services) se
     * règle par {@code graal.kerberos.cluster-cidrs} — graal-api ne lit pas ceux du cluster (le Role n'a pas les nœuds).
     */
    public static final String DEFAULT_CLUSTER_CIDRS = "10.42.0.0/16,10.43.0.0/16,2001:cafe:42::/56,2001:cafe:43::/112";

    /**
     * Les adresses du cluster que le KDC d'un realm déclaré ne vise JAMAIS, même ouvertes par
     * {@code graal.connections.allowed-cidrs} : {@code configured} ({@code a,b,c}) ; vide = {@link #DEFAULT_CLUSTER_CIDRS} ;
     * {@code none} = aucune (geste d'exploitant, banc seul : un KDC dans les pods du cluster d'exécution).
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

    /** Vrai si {@code host} est une IPv4 en notation pointée stricte (quatre nombres décimaux de 0 à 255). */
    public static boolean strictIpv4(String host) {
        return host != null && IPV4.matcher(host).matches();
    }

    /** Vrai pour une adresse DÉGUISÉE en nom : dernière étiquette numérique ou hexadécimale, sans être une IPv4 stricte. */
    public static boolean disguisedAddress(String host) {
        if (host == null || host.isEmpty() || strictIpv4(host)) {
            return false;
        }
        String h = host.endsWith(".") ? host.substring(0, host.length() - 1) : host;
        String last = h.substring(h.lastIndexOf('.') + 1);
        return NUMERIC_LABEL.matcher(last).matches();
    }

    /**
     * {@code null} si {@code entry} ({@code hôte[:port]}, déjà en minuscules) est un KDC de realm DÉCLARÉ acceptable ;
     * sinon la raison, texte fixe : un nom DNS ou une IPv4 stricte, un port de 1 à 65535, jamais {@code localhost} ni un
     * nom du cluster, jamais une adresse déguisée, jamais boucle locale, lien local, adresse non spécifiée ni multidiffusion.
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
        // Revue K2/K4 (mineur 4) : un nom court (une seule étiquette) n'a de sens que par les domaines de recherche — ceux
        // du cluster pour un run ({@code <service>} du namespace). Un nom pleinement qualifié ou une IPv4 stricte seulement.
        String bare = host.endsWith(".") ? host.substring(0, host.length() - 1) : host;
        if (!strictIpv4(host) && !bare.contains(".")) {
            return "kdcs entries must be a fully qualified DNS name (at least two labels) or an IPv4 address: a short name resolves through the search domains of the cluster";
        }
        if (strictIpv4(host)) {
            InetAddress ip;
            try {
                ip = InetAddress.getByName(host); // un littéral : aucune résolution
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
