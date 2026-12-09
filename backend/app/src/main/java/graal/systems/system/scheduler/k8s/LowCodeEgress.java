package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.StandardErrorCodes;
import lombok.extern.slf4j.Slf4j;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * L'egress d'un run low-code vers les destinations de SES secrets (décision de l'orchestrateur du
 * 2026-10-02, mesure k3d de la revue de sécurité) : la NetworkPolicy du run n'ouvrait que DNS, l'API,
 * Keycloak et S3 — la base déclarée était aussi fermée qu'un hôte arbitraire, et aucun connecteur SQL
 * ne pouvait la joindre.
 *
 * <p>Une destination est le label {@code lowcode-host} d'un secret REMIS (lié au projet du job, à son
 * hôte, et lisible par l'identité du job : {@link LowCodeSecrets}) ; rien d'autre n'ouvre d'egress, et
 * rien n'est ouvert sans secret remis. L'hôte est résolu AU LANCEMENT : une entrée {@code /32} (ou
 * {@code /128}) par adresse, sur le seul port de la destination.</p>
 *
 * <p><strong>Limite, écrite</strong> : si le DNS de la destination change PENDANT le run, la nouvelle
 * adresse n'est pas ouverte (le run échoue à la connexion, il ne joint jamais autre chose) ; elle le
 * sera au run suivant. Un compte Azure ({@code *.blob.core.windows.net}) change d'adresses : un run
 * long peut le perdre.</p>
 *
 * <p>Refusé même lié à un secret : boucle locale, lien local ({@code 169.254.169.254}, métadonnées du
 * nœud), adresse nulle, multidiffusion.</p>
 */
@Slf4j
final class LowCodeEgress {

    private LowCodeEgress() {
    }

    /** {@code [{cidr, ports}]} pour le gabarit ; erreur LOWCODE_SECRET si une destination ne se résout pas. */
    static List<Map<String, Object>> resolve(Set<String> destinations) {
        return resolve(destinations, message -> StandardErrorCodes.LOWCODE_SECRET.wrapAsException(message), "low-code secret");
    }

    /**
     * La même résolution pour un autre appelant (le catalogue {@code hive} d'un Trino dédié, ADR 0106, lot H2c) : ses
     * refus sortent sous SON code, et le journal dit pour quoi l'egress s'ouvre.
     */
    static List<Map<String, Object>> resolve(Set<String> destinations, java.util.function.Function<String, RuntimeException> refusal, String what) {
        List<Map<String, Object>> egress = new ArrayList<>();
        for (String destination : destinations) {
            int colon = destination.lastIndexOf(':');
            String host = destination.substring(0, colon);
            int port = Integer.parseInt(destination.substring(colon + 1));
            InetAddress[] addresses;
            try {
                addresses = InetAddress.getAllByName(host);
            } catch (UnknownHostException e) {
                throw refusal.apply("The destination " + destination + " of a " + what + " does not resolve");
            }
            for (InetAddress address : addresses) {
                if (address.isLoopbackAddress() || address.isLinkLocalAddress() || address.isAnyLocalAddress() || address.isMulticastAddress()) {
                    throw refusal.apply("The destination " + destination + " resolves to a refused address");
                }
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("cidr", address.getHostAddress() + (address instanceof Inet6Address ? "/128" : "/32"));
                entry.put("ports", List.of(port));
                egress.add(entry);
            }
            log.info("Egress ({}) ouvert vers {} ({} adresse(s), port {})", what, host, addresses.length, port);
        }
        return egress;
    }
}
