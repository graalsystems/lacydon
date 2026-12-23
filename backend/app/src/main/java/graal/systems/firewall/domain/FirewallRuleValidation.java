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
 * The validation of a firewall rule, on creation as on modification (2026-10-06). Before,
 * four {@code TODO}s and nothing else: any string went to the database, then into the template
 * {@code network-policies-egress-whitelist.yaml.ftl}, which copies {@code target} and each port AS
 * IS into the YAML of a NetworkPolicy (a target {@code "1.2.3.4/32\n  - to: …"} added
 * lines to it), and into {@code FirewallRuleHandler#checkIp}, which resolves {@code source} with
 * {@code InetAddress.getByName} — a DNS resolution on the event loop for a host name.
 *
 * <p>What is required, aligned with the console form ({@code firewall-forms.ts}):</p>
 * <ul>
 *   <li>{@code type}: {@code ingress} or {@code egress} (the contract makes it an enumeration), stored in lower
 *   case;</li>
 *   <li>{@code protocol}: {@code tcp}, {@code udp} or {@code any}, case-insensitive (the seed writes {@code
 *   TCP});</li>
 *   <li>{@code ports}: {@code *}, or a list of ports and {@code start-end} ranges, from 1 to 65535,
 *       a range strictly increasing;</li>
 *   <li>the EXTERNAL side — {@code source} of an ingress rule, {@code target} of an egress one —: a literal IPv4
 *       address or IPv4 CIDR block (never a name to resolve);</li>
 *   <li>the PLATFORM side — {@code target} of an ingress rule, {@code source} of an egress one —: a name
 *       ({@code internal}, {@code console}, {@code graal-run}…) or, as the legacy code allowed, a
 *       CIDR block.</li>
 * </ul>
 * Error: 400 {@code MISSING_PARAMETER} or {@code WRONG_TYPE_PARAMETER}, which name the field.
 */
final class FirewallRuleValidation {

    static final Set<String> TYPES = Set.of("ingress", "egress");
    static final Set<String> PROTOCOLS = Set.of("tcp", "udp", "any");

    /** A platform name: a DNS label (RFC 1123), like Service names. */
    static final Pattern PLATFORM_NAME = Pattern.compile("^[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?$");
    private static final Pattern PORT = Pattern.compile("^\\d{1,5}$");

    private FirewallRuleValidation() {
    }

    /** Validates the rule and stores {@code type} in lower case; throws an {@link InternalException} 400 otherwise. */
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
