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
 * ADR 0114, lot K2 (PR 3) : la sortie d'un run vers les KDC d'un realm DÉCLARÉ par le locataire
 * ({@code RunConnections.Destinations#realmKdcs}) — une destination que le locataire choisit, donc les gardes de
 * destination de la plateforme, plus strictes que celles d'un hôte de connexion d'avant (revue sécurité de #941, n° 2) :
 *
 * <ol>
 *   <li>la FORME, relue au lancement ({@link KerberosKdcs#problem}) : nom DNS ou IPv4 stricte, jamais un nom du cluster
 *       ni de l'hôte, jamais une adresse déguisée ({@code 0x7f.1}) ;</li>
 *   <li>le nom RÉSOLU ici, et CHAQUE adresse passée à la politique de destination de graal-api
 *       ({@link DestinationPolicy#allows}, {@code graal.connections.allowed-cidrs}) : boucle locale, lien local (dont
 *       {@code 169.254.169.254}), adresse non spécifiée, multidiffusion refusées toujours ; privées (RFC 1918), CGNAT
 *       ({@code 100.64/10}, l'espace des pods de nombreux clusters), ULA, IPv4 embarquée refusées SAUF plage ouverte par
 *       l'exploitant — un geste d'exploitation, jamais une option de locataire ;</li>
 *   <li>le run reçoit un egress {@code /32} (ou {@code /128}) par adresse résolue, TCP sur le seul port du KDC (le
 *       {@code krb5.conf} du run est TCP seul) — la règle de tous les hôtes des connexions ({@code LowCodeEgress}), donc
 *       aussi sa limite : une adresse changée pendant le run n'est pas ouverte.</li>
 * </ol>
 *
 * <p>graal-api ne parle jamais à ces KDC (lot K4) : il ne fait que résoudre leur nom.</p>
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

    /** Avec les CIDR du cluster réglés ({@code graal.kerberos.cluster-cidrs}, {@link KerberosKdcs#clusterAddresses}). */
    static List<Map<String, Object>> resolve(Set<String> realmKdcs, DestinationPolicy policy, Predicate<InetAddress> clusterAddress,
                                             Function<String, RuntimeException> refusal) {
        return resolve(realmKdcs, policy, clusterAddress, refusal, InetAddress::getAllByName);
    }

    /**
     * Revue sécurité de K2/K4 (2026-11-25, mineur 4) : le nom est résolu ABSOLU ({@code hôte.}, aucun domaine de recherche
     * de graal-api), et une adresse des pods ou des services du cluster ({@code clusterAddress}) est refusée MÊME ouverte
     * par {@code graal.connections.allowed-cidrs}.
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
            log.info("Egress (KDC d'un realm déclaré) ouvert vers {} ({} adresse(s), port {})", host, addresses.length, port);
        }
        return egress;
    }
}
