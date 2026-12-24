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
 * Where a device is allowed to send graal-api (security review of 2026-10-01, point 2, ADR 0027).
 *
 * <p>{@link KubeconfigPolicy} refuses whatever makes graal-api EXECUTE or READ something
 * (exec-plugin, local file, proxy). It says nothing about the ADDRESS: a device kubeconfig whose
 * {@code server} targets {@code http://127.0.0.1:8080}, {@code http://169.254.169.254}, the low-code
 * service, Keycloak or a sweep of the internal network turned graal-api into a blind SSRF probe —
 * it connects there on every run, every cleanup, every event follow-up.</p>
 *
 * <p>For each {@code clusters[].cluster} of a device's kubeconfig:</p>
 * <ul>
 *   <li>{@code server} in {@code https://};</li>
 *   <li>{@code certificate-authority-data} present (no "trust me" TLS);</li>
 *   <li>EVERY address of the host (resolved if it is a name) within
 *       {@code graal.devices.allowed-apiserver-cidrs} — <strong>empty by default, hence refusal</strong>:
 *       the range of the WireGuard tunnels has to be declared;</li>
 *   <li>never a loopback, link-local (including 169.254.169.254), "any" or multicast address, nor
 *       an address of the pod / service CIDRs of the platform's cluster
 *       ({@code graal.devices.forbidden-cidrs}), even if the allowlist covers them.</li>
 * </ul>
 * <p>The {@code server} is a <strong>literal IP</strong> (since the control review of
 * 2026-10-01, N2): a name would be resolved at check time and then again by fabric8 (DNS rebinding).</p>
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
     * The address if {@code host} is a CANONICAL literal IP, without any DNS resolution: dotted
     * IPv4 (four decimal bytes, no leading zero) or hexadecimal IPv6. Refused: any name,
     * the decimal or hexadecimal notation of an IPv4 ({@code 3232235777}, {@code 0x7f000001}), IPv4
     * embedded in IPv6 ({@code ::ffff:10.0.0.1}, {@code ::10.0.0.1}) — as many ways
     * of writing an address that the allowlist would not recognize in its usual form.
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
            InetAddress address = InetAddress.getByName(host); // validated literal: no DNS
            if (v6 && !(address instanceof java.net.Inet6Address)) {
                return Optional.empty(); // ::ffff:a.b.c.d written another way
            }
            return Optional.of(address);
        } catch (UnknownHostException e) {
            return Optional.empty();
        }
    }

    /** An IPv4 or IPv6 CIDR block; an address of another family is never in it. */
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
     * Do the two kubeconfigs designate the SAME clusters (apiserver address and CA)? A token
     * renewal changes nothing; another server or another CA does (control
     * review of 2026-10-01, N3). Unreadable on either side: no.
     */
    public boolean sameClusters(String before, String after) {
        return KubeconfigPolicy.sameClusters(before, after);
    }

    /** The reason for the refusal, or empty if every apiserver of the kubeconfig is an allowed target. */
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
        // Control review of 2026-10-01, N2: a literal ADDRESS, never a name. A name is
        // resolved at check time and then again when fabric8 connects: a DNS that changes its
        // answer in between (rebinding) sent graal-api wherever it wanted.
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
