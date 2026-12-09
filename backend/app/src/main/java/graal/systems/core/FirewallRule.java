package graal.systems.core;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.google.common.collect.Lists;
import lombok.Data;
import org.springframework.data.annotation.Id;
import org.springframework.data.annotation.Transient;
import org.springframework.data.domain.Persistable;

import java.io.Serializable;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;

@Data
public class FirewallRule implements Serializable, Persistable<String> {
    /**
     * A incremental unique identifier.
     */
    @Id
    private String id;
    /**
     * A description.
     */
    private String description;
    /**
     * Represent the instant of the creation of this firewall rule.
     */
    private Instant created;
    /**
     * Represent the instant when the firewall rule has been updated.
     */
    private Instant updated;

    private String type;
    private String protocol;
    private String ports;
    private String source;
    private String target;
    /**
     * A raw bucket containing all the specific properties of the firewall rule.
     */
    private Metadata metadata;

    public List<String> getPortList() {
        return ports == null ? Lists.newArrayList() : Arrays.asList(ports.split(","));
    }

    /**
     * Une ADRESSE IPv4 seule devient un bloc {@code /32} : c'est ce que lit le gabarit des NetworkPolicy
     * ({@code ipBlock.cidr}). Un nom de la plateforme (la cible d'une entrante : {@code internal},
     * {@code console}…) est rendu tel quel — avant, il devenait {@code console/32}, et c'est ce que
     * l'écriture renvoyait en base (le dépôt lit ce getter). {@code null} reste {@code null}.
     */
    public String getTarget() {
        if (target == null || target.contains("/") || !IPV4_ADDRESS.matcher(target).matches()) {
            return target;
        }
        return String.format("%s/32", target);
    }

    private static final java.util.regex.Pattern IPV4_ADDRESS = java.util.regex.Pattern.compile("^\\d{1,3}(\\.\\d{1,3}){3}$");

    private static final String OCTET = "(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)";
    private static final java.util.regex.Pattern IPV4 = java.util.regex.Pattern.compile("^" + OCTET + "(\\." + OCTET + "){3}$");
    private static final java.util.regex.Pattern IPV4_CIDR = java.util.regex.Pattern.compile("^" + OCTET + "(\\." + OCTET + "){3}/(3[0-2]|[12]?\\d)$");

    /** Une adresse IPv4 LITTÉRALE (jamais un nom : rien n'est résolu). Partagé par la validation et la vérification d'accès. */
    public static boolean isIpv4Address(String value) {
        return value != null && IPV4.matcher(value).matches();
    }

    /** Une adresse IPv4 littérale ou un bloc CIDR IPv4. */
    public static boolean isIpv4AddressOrCidr(String value) {
        return isIpv4Address(value) || value != null && IPV4_CIDR.matcher(value).matches();
    }

    /** Le sens normalisé ({@code ingress}/{@code egress}, minuscules, sans blancs), {@code null} s'il manque. */
    public static String normalizedType(String type) {
        return type == null ? null : type.trim().toLowerCase(java.util.Locale.ROOT);
    }

    @Transient
    public boolean isNew() {
        return true;
    }
}
