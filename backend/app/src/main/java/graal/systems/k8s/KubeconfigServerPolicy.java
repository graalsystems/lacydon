package graal.systems.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.KubeconfigPolicy;
import graal.systems.core.net.DestinationPolicy;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.InetAddress;
import java.net.URI;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Where a TENANT ADMINISTRATOR can send graal-api through the kubeconfig of their private
 * infrastructure (2026-10-23). The platform administrator is not subject to it. Replayed at each
 * construction of the client of an untrusted target, with address pinning ({@link #pin}, 2026-10-24).
 *
 * <p>{@link KubeconfigPolicy} refuses what makes something run or be read inside graal-api; it
 * says nothing about the ADDRESS. Yet graal-api connects to the kubeconfig's apiserver at each run, at each
 * cleanup, when following events: a {@code server} pointing at the low-code service, Keycloak,
 * {@code 169.254.169.254} or the internal network would turn it into an SSRF probe (same reasoning as
 * {@code DeviceApiserverPolicy}, ADR 0027). For EACH {@code clusters[].cluster.server}:</p>
 * <ul>
 *   <li>either the URL is, identically, in {@code graal.infrastructures.kubeconfig.allowed-servers}
 *       (comma-separated list of URLs, EMPTY by default; the chart may put the apiserver of the
 *       platform cluster there, so that a tenant targets another namespace of the same cluster);</li>
 *   <li>or it is {@code https://} and its host passes {@link DestinationPolicy#STRICT} (ADR 0070:
 *       no internal name, no private, loopback, link-local, CGNAT… address after resolution).</li>
 * </ul>
 * <p><b>Known limit — DNS rebinding</b>: as for data connections, the name is resolved here
 * then again by the client; the authoritative defense remains the graal-api egress NetworkPolicy.</p>
 */
@Component
public class KubeconfigServerPolicy {

    public static final String ALLOWED_SERVERS_PROPERTY = "graal.infrastructures.kubeconfig.allowed-servers";

    /** The single reason for a refused host, whether it does not resolve or its address is forbidden (no DNS oracle). */
    public static final String NOT_ALLOWED = "the host is not allowed or cannot be resolved (a public address, or an URL listed in "
            + ALLOWED_SERVERS_PROPERTY + " by the platform)";

    private final Set<String> allowedServers;
    private final DestinationPolicy.Resolver resolver;

    @Autowired
    public KubeconfigServerPolicy(@Value("${" + ALLOWED_SERVERS_PROPERTY + ":}") String allowedServers) {
        this(allowedServers, DestinationPolicy.DNS);
    }

    public KubeconfigServerPolicy(String allowedServers, DestinationPolicy.Resolver resolver) {
        this.allowedServers = Arrays.stream(StringUtils.defaultString(allowedServers).split(","))
                .map(KubeconfigServerPolicy::normalize)
                .filter(StringUtils::isNotEmpty)
                .collect(Collectors.toUnmodifiableSet());
        this.resolver = resolver;
    }

    /** No allow list, real DNS resolution: the default state. */
    public static KubeconfigServerPolicy closed() {
        return new KubeconfigServerPolicy("", DestinationPolicy.DNS);
    }

    private static String normalize(String url) {
        return StringUtils.removeEnd(StringUtils.trimToEmpty(url), "/");
    }

    /** A refusal: the offending address and its reason (fixed text, no resolved address). */
    public record Refusal(String server, String reason) {
    }

    /** The first refused {@code server} of the kubeconfig (YAML admitted by {@link KubeconfigPolicy}), or empty. */
    public Optional<Refusal> violation(String content) {
        List<String> servers;
        try {
            servers = KubeconfigPolicy.servers(content);
        } catch (IllegalArgumentException e) {
            return Optional.of(new Refusal("?", e.getMessage()));
        }
        if (servers.isEmpty()) {
            return Optional.of(new Refusal("?", "the kubeconfig declares no cluster"));
        }
        for (String server : servers) {
            Optional<String> reason = refusal(server);
            if (reason.isPresent()) {
                return Optional.of(new Refusal(server, reason.get()));
            }
        }
        return Optional.empty();
    }

    /** The validated address of an apiserver, to which the client connects (the TLS name stays that of the URL). */
    public record Pin(String host, InetAddress address) {
        /** The line of the {@code hosts} file that the client's Vert.x resolver will read. */
        public String hostsLine() {
            return this.address.getHostAddress() + " " + this.host + "\n";
        }
    }

    /** Refusal of an apiserver when building a client: the reason is a fixed text. */
    public static final class RefusedServerException extends IllegalArgumentException {
        public RefusedServerException(String reason) {
            super(reason);
        }
    }

    /**
     * Replays the rule for a client's apiserver and returns the address to pin (2026-10-24, DNS rebinding):
     * the name is resolved ONCE, each address is checked ({@link DestinationPolicy#isForbidden}, except
     * allow-listed URLs), and the client will connect to the first one — never to a new answer
     * from the DNS. A literal IP is pinned to itself.
     *
     * @throws RefusedServerException if the apiserver is not permitted or does not resolve
     */
    public Pin pin(String server) {
        URI uri;
        try {
            uri = URI.create(StringUtils.trimToEmpty(server));
        } catch (IllegalArgumentException e) {
            throw new RefusedServerException("not a URL");
        }
        String host = uri.getHost();
        if (StringUtils.isBlank(host)) {
            throw new RefusedServerException("server has no host");
        }
        String bare = host.startsWith("[") && host.endsWith("]") ? host.substring(1, host.length() - 1) : host;
        InetAddress[] addresses;
        try {
            addresses = this.resolver.resolve(bare);
        } catch (java.net.UnknownHostException e) {
            throw new RefusedServerException(NOT_ALLOWED);
        }
        if (addresses == null || addresses.length == 0) {
            throw new RefusedServerException(NOT_ALLOWED);
        }
        if (!this.allowedServers.contains(normalize(server))) {
            Optional<String> reason = refusal(server, h -> addresses);
            if (reason.isPresent()) {
                throw new RefusedServerException(reason.get());
            }
        }
        return new Pin(bare, addresses[0]);
    }

    private Optional<String> refusal(String server) {
        return refusal(server, this.resolver);
    }

    private Optional<String> refusal(String server, DestinationPolicy.Resolver resolver) {
        if (this.allowedServers.contains(normalize(server))) {
            return Optional.empty();
        }
        URI uri;
        try {
            uri = URI.create(server.trim());
        } catch (IllegalArgumentException e) {
            return Optional.of("not a URL");
        }
        if (!"https".equalsIgnoreCase(uri.getScheme())) {
            return Optional.of("the server must use https");
        }
        if (uri.getRawUserInfo() != null) {
            return Optional.of("the server URL must not carry credentials");
        }
        try {
            DestinationPolicy.STRICT.check(uri.getHost(), resolver);
        } catch (DestinationPolicy.RefusedDestinationException e) {
            // Counter-review (G): ONE reason for "does not resolve" and "forbidden address" — otherwise the answer tells
            // the tenant whether a name exists in the platform's DNS.
            return Optional.of(NOT_ALLOWED);
        }
        return Optional.empty();
    }
}
