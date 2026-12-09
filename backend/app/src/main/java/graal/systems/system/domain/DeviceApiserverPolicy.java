package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.KubeconfigPolicy;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Où un device a le droit d'envoyer graal-api (revue sécurité du 2026-10-01, point 2, ADR 0027).
 *
 * <p>{@link KubeconfigPolicy} refuse ce qui fait EXÉCUTER ou LIRE quelque chose dans graal-api
 * (exec-plugin, fichier local, proxy). Elle ne dit rien de l'ADRESSE : un kubeconfig de device dont
 * le {@code server} vise {@code http://127.0.0.1:8080}, {@code http://169.254.169.254}, le service
 * low-code, Keycloak ou un balayage du réseau interne faisait de graal-api une sonde SSRF aveugle —
 * il s'y connecte à chaque run, à chaque nettoyage, au suivi des événements.</p>
 *
 * <p>Pour chaque {@code clusters[].cluster} du kubeconfig d'un device :</p>
 * <ul>
 *   <li>{@code server} en {@code https://} ;</li>
 *   <li>{@code certificate-authority-data} présent (pas de TLS « faites-moi confiance ») ;</li>
 *   <li>CHAQUE adresse de l'hôte (résolu s'il est nommé) dans
 *       {@code graal.devices.allowed-apiserver-cidrs} — <strong>vide par défaut, donc refus</strong> :
 *       la plage des tunnels WireGuard se déclare ;</li>
 *   <li>jamais une adresse de bouclage, link-local (dont 169.254.169.254), « any » ou multicast, ni
 *       une adresse des CIDR pods / services du cluster de la plateforme
 *       ({@code graal.devices.forbidden-cidrs}), même si la liste blanche les couvre.</li>
 * </ul>
 * <p>Le {@code server} est une <strong>IP littérale</strong> (depuis la revue de contrôle du
 * 2026-10-01, N2) : un nom serait résolu au contrôle puis de nouveau par fabric8 (rebinding DNS).</p>
 */
@Slf4j
@Component
public class DeviceApiserverPolicy {

    private final List<Cidr> allowed;
    private final List<Cidr> forbidden;
    private final String allowedProperty;

    @Autowired
    public DeviceApiserverPolicy(@Value("${graal.devices.allowed-apiserver-cidrs:}") String allowedCidrs,
                                 @Value("${graal.devices.forbidden-cidrs:10.42.0.0/16,10.43.0.0/16}") String forbiddenCidrs) {
        this.allowed = matchers(allowedCidrs);
        this.forbidden = matchers(forbiddenCidrs);
        this.allowedProperty = StringUtils.defaultString(allowedCidrs);
    }

    private static List<Cidr> matchers(String cidrs) {
        return Arrays.stream(StringUtils.defaultString(cidrs).split(","))
                .map(String::trim).filter(StringUtils::isNotEmpty)
                .map(Cidr::parse).toList();
    }

    private static final java.util.regex.Pattern IPV4_DOTTED =
            java.util.regex.Pattern.compile("(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)(\\.(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)){3}");
    private static final java.util.regex.Pattern IPV6_HEX = java.util.regex.Pattern.compile("[0-9A-Fa-f:]{2,39}");

    /**
     * L'adresse si {@code host} est une IP littérale CANONIQUE, sans aucune résolution DNS : IPv4
     * pointée (quatre octets décimaux, sans zéro de tête) ou IPv6 hexadécimale. Refusées : tout nom,
     * la notation décimale ou hexadécimale d'un IPv4 ({@code 3232235777}, {@code 0x7f000001}), l'IPv4
     * encapsulée dans l'IPv6 ({@code ::ffff:10.0.0.1}, {@code ::10.0.0.1}) — autant de façons
     * d'écrire une adresse que la liste blanche ne reconnaîtrait pas sous sa forme usuelle.
     */
    static Optional<InetAddress> ipLiteral(String host) {
        if (host == null) {
            return Optional.empty();
        }
        boolean v4 = IPV4_DOTTED.matcher(host).matches();
        boolean v6 = host.contains(":") && IPV6_HEX.matcher(host).matches();
        if (!v4 && !v6) {
            return Optional.empty();
        }
        try {
            InetAddress address = InetAddress.getByName(host); // littéral validé : aucun DNS
            if (v6 && !(address instanceof java.net.Inet6Address)) {
                return Optional.empty(); // ::ffff:a.b.c.d sous une autre écriture
            }
            return Optional.of(address);
        } catch (UnknownHostException e) {
            return Optional.empty();
        }
    }

    /** Un bloc CIDR IPv4 ou IPv6 ; une adresse d'une autre famille n'y est jamais. */
    record Cidr(byte[] network, int prefix) {
        static Cidr parse(String cidr) {
            String[] parts = cidr.split("/", 2);
            try {
                byte[] network = InetAddress.getByName(parts[0]).getAddress();
                int prefix = parts.length == 2 ? Integer.parseInt(parts[1]) : network.length * 8;
                if (prefix < 0 || prefix > network.length * 8) {
                    throw new IllegalArgumentException("invalid CIDR prefix: " + cidr);
                }
                return new Cidr(network, prefix);
            } catch (UnknownHostException | NumberFormatException e) {
                throw new IllegalArgumentException("invalid CIDR: " + cidr, e);
            }
        }

        boolean contains(InetAddress address) {
            byte[] candidate = address.getAddress();
            if (candidate.length != this.network.length) {
                return false;
            }
            int full = this.prefix / 8;
            for (int i = 0; i < full; i++) {
                if (candidate[i] != this.network[i]) {
                    return false;
                }
            }
            int rest = this.prefix % 8;
            if (rest == 0) {
                return true;
            }
            int mask = (0xFF << (8 - rest)) & 0xFF;
            return (candidate[full] & mask) == (this.network[full] & mask);
        }
    }

    /**
     * Les deux kubeconfigs désignent-ils les MÊMES clusters (adresse et CA de l'apiserver) ? Un
     * renouvellement de jeton ne change rien ; un autre serveur ou une autre CA, si (revue de
     * contrôle du 2026-10-01, N3). Illisible d'un côté ou de l'autre : non.
     */
    public boolean sameClusters(String before, String after) {
        return KubeconfigPolicy.sameClusters(before, after);
    }

    /** La raison du refus, ou vide si chaque apiserver du kubeconfig est une cible permise. */
    public Optional<String> violation(String kubeconfig) {
        String content;
        try {
            content = KubeconfigPolicy.requireAllowed(kubeconfig);
        } catch (IllegalArgumentException e) {
            return Optional.of(e.getMessage());
        }
        List<Map<?, ?>> clusters = new ArrayList<>();
        try {
            for (Object document : new Yaml(new SafeConstructor(new LoaderOptions())).loadAll(content)) {
                if (document instanceof Map<?, ?> map && map.get("clusters") instanceof List<?> list) {
                    for (Object item : list) {
                        if (item instanceof Map<?, ?> named && named.get("cluster") instanceof Map<?, ?> cluster) {
                            clusters.add(cluster);
                        } else {
                            return Optional.of("a cluster entry has no 'cluster' mapping");
                        }
                    }
                }
            }
        } catch (RuntimeException e) {
            return Optional.of("unreadable YAML");
        }
        if (clusters.isEmpty()) {
            return Optional.of("the kubeconfig declares no cluster");
        }
        for (Map<?, ?> cluster : clusters) {
            Optional<String> refusal = clusterViolation(cluster);
            if (refusal.isPresent()) {
                return refusal;
            }
        }
        return Optional.empty();
    }

    private Optional<String> clusterViolation(Map<?, ?> cluster) {
        String server = String.valueOf(cluster.get("server"));
        URI uri;
        try {
            uri = URI.create(server.trim());
        } catch (IllegalArgumentException e) {
            return Optional.of("server '" + server + "' is not a URL");
        }
        if (!"https".equalsIgnoreCase(uri.getScheme())) {
            return Optional.of("server must use https (got '" + uri.getScheme() + "')");
        }
        Object ca = cluster.get("certificate-authority-data");
        if (ca == null || StringUtils.isBlank(ca.toString())) {
            return Optional.of("certificate-authority-data is required for a device apiserver");
        }
        String host = uri.getHost();
        if (StringUtils.isBlank(host)) {
            return Optional.of("server has no host");
        }
        if (host.startsWith("[") && host.endsWith("]")) {
            host = host.substring(1, host.length() - 1);
        }
        // Revue de contrôle du 2026-10-01, N2 : une ADRESSE littérale, jamais un nom. Un nom se
        // résout au contrôle puis de nouveau à la connexion de fabric8 : un DNS qui change de
        // réponse entre les deux (rebinding) envoyait graal-api où il voulait.
        Optional<InetAddress> literal = ipLiteral(host);
        if (literal.isEmpty()) {
            return Optional.of("server must be an IP literal (dotted IPv4 or bracketed IPv6), not '" + host
                    + "': a host name can be rebound between this check and the connection");
        }
        for (InetAddress address : new InetAddress[]{literal.get()}) {
            String ip = address.getHostAddress();
            if (address.isLoopbackAddress() || address.isLinkLocalAddress() || address.isAnyLocalAddress()
                    || address.isMulticastAddress()) {
                return Optional.of("server address " + ip + " is loopback, link-local, any or multicast");
            }
            if (this.forbidden.stream().anyMatch(m -> m.contains(address))) {
                return Optional.of("server address " + ip + " is in graal.devices.forbidden-cidrs (pods / services of the platform cluster)");
            }
            if (this.allowed.stream().noneMatch(m -> m.contains(address))) {
                return Optional.of(this.allowed.isEmpty()
                        ? "graal.devices.allowed-apiserver-cidrs is empty: no device apiserver is allowed until the platform declares the device network"
                        : "server address " + ip + " is outside graal.devices.allowed-apiserver-cidrs (" + this.allowedProperty.toLowerCase(Locale.ROOT) + ")");
            }
        }
        return Optional.empty();
    }
}
