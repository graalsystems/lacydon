package graal.systems.firewall.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.FirewallRule;
import graal.systems.core.InternalException;
import graal.systems.core.SharedErrorCodes;
import org.apache.commons.lang3.StringUtils;

import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * La validation d'une règle de pare-feu, à la création comme à la modification (2026-10-06). Avant,
 * quatre {@code TODO} et rien d'autre : n'importe quelle chaîne partait en base, puis dans le gabarit
 * {@code network-policies-egress-whitelist.yaml.ftl}, qui recopie {@code target} et chaque port TELS
 * QUELS dans le YAML d'une NetworkPolicy (une cible {@code "1.2.3.4/32\n  - to: …"} y ajoutait des
 * lignes), et dans {@code FirewallRuleHandler#checkIp}, qui résout {@code source} par
 * {@code InetAddress.getByName} — une résolution DNS sur la boucle d'événements pour un nom d'hôte.
 *
 * <p>Ce qui est exigé, aligné sur le formulaire de la console ({@code firewall-forms.ts}) :</p>
 * <ul>
 *   <li>{@code type} : {@code ingress} ou {@code egress} (le contrat en fait une énumération), rangé en minuscules ;</li>
 *   <li>{@code protocol} : {@code tcp}, {@code udp} ou {@code any}, sans égard à la casse (le seed écrit {@code TCP}) ;</li>
 *   <li>{@code ports} : {@code *}, ou une liste de ports et de plages {@code début-fin}, de 1 à 65535,
 *       une plage strictement croissante ;</li>
 *   <li>le côté EXTERNE — {@code source} d'une entrante, {@code target} d'une sortante — : une adresse
 *       IPv4 ou un bloc CIDR IPv4, littéral (jamais un nom à résoudre) ;</li>
 *   <li>le côté PLATEFORME — {@code target} d'une entrante, {@code source} d'une sortante — : un nom
 *       ({@code internal}, {@code console}, {@code graal-run}…) ou, comme le legacy l'admettait, un
 *       bloc CIDR.</li>
 * </ul>
 * Erreur : 400 {@code MISSING_PARAMETER} ou {@code WRONG_TYPE_PARAMETER}, qui nomment le champ.
 */
final class FirewallRuleValidation {

    static final Set<String> TYPES = Set.of("ingress", "egress");
    static final Set<String> PROTOCOLS = Set.of("tcp", "udp", "any");

    /** Un nom de la plateforme : une étiquette DNS (RFC 1123), comme les noms de Service. */
    static final Pattern PLATFORM_NAME = Pattern.compile("^[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?$");
    private static final Pattern PORT = Pattern.compile("^\\d{1,5}$");

    private FirewallRuleValidation() {
    }

    /** Valide la règle et range {@code type} en minuscules ; lève une {@link InternalException} 400 sinon. */
    static void validate(FirewallRule rule) {
        String type = FirewallRule.normalizedType(required("type", rule.getType()));
        if (!TYPES.contains(type)) {
            throw wrong("type", "one of ingress, egress", rule.getType());
        }
        rule.setType(type);

        String protocol = required("protocol", rule.getProtocol());
        if (!PROTOCOLS.contains(protocol.toLowerCase(Locale.ROOT))) {
            throw wrong("protocol", "one of tcp, udp, any", protocol);
        }

        String ports = required("ports", rule.getPorts());
        if (!isPortSpec(ports)) {
            throw wrong("ports", "*, or a list of ports or ascending ranges between 1 and 65535 (443, 80,443, 8000-8080)", ports);
        }

        String source = required("source", rule.getSource());
        String target = required("target", rule.getTarget());
        boolean egress = "egress".equals(type);
        String external = egress ? "target" : "source";
        String platform = egress ? "source" : "target";
        String externalValue = egress ? target : source;
        String platformValue = egress ? source : target;
        if (!isAddress(externalValue)) {
            throw wrong(external, "an IPv4 address or CIDR block", externalValue);
        }
        if (!PLATFORM_NAME.matcher(platformValue).matches() && !isAddress(platformValue)) {
            throw wrong(platform, "a platform name (internal, console, api, mcp, graal-run) or an IPv4 CIDR block", platformValue);
        }
    }

    static boolean isAddress(String value) {
        return FirewallRule.isIpv4AddressOrCidr(value);
    }

    static boolean isPortSpec(String value) {
        if ("*".equals(value)) {
            return true;
        }
        for (String part : value.split(",", -1)) {
            String[] bounds = part.trim().split("-", -1);
            if (bounds.length == 1) {
                if (!isPort(bounds[0])) {
                    return false;
                }
            } else if (bounds.length == 2) {
                if (!isPort(bounds[0]) || !isPort(bounds[1]) || Integer.parseInt(bounds[0]) >= Integer.parseInt(bounds[1])) {
                    return false;
                }
            } else {
                return false;
            }
        }
        return true;
    }

    private static boolean isPort(String raw) {
        if (!PORT.matcher(raw).matches()) {
            return false;
        }
        int port = Integer.parseInt(raw);
        return port >= 1 && port <= 65535;
    }

    private static String required(String field, String value) {
        if (StringUtils.isBlank(value)) {
            throw SharedErrorCodes.MISSING_PARAMETER.wrapAsException(field);
        }
        return value.trim();
    }

    private static InternalException wrong(String field, String expected, String value) {
        return SharedErrorCodes.WRONG_TYPE_PARAMETER.wrapAsException(field, expected, value);
    }
}
