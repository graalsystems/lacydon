package graal.systems.system.domain.notifications;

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

import org.apache.hc.client5.http.DnsResolver;
import org.apache.hc.client5.http.SystemDefaultDnsResolver;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.Arrays;
import java.util.Locale;

/**
 * Where a notification webhook is allowed to go. The URL is chosen by the job's author and
 * called FROM graal-api: without a guard, it is a server-side request forgery (SSRF) toward the cluster
 * network — internal services, apiserver, node metadata (169.254.169.254).
 *
 * <p>The guard applies to the ADDRESSES, at the DNS resolution of the connection itself
 * ({@link #resolver}): a public name that resolves to a private address is refused, and the
 * client connects to the verified addresses, not to a second resolution (DNS rebinding).</p>
 *
 * <p>Graal is self-hostable: a customer may target a service on their own network.
 * {@code graal.notifications.webhook.allow-private-networks=true} allows it, knowingly.</p>
 */
final class WebhookDestinations {

    private WebhookDestinations() {
    }

    /** {@code http} or {@code https}, a host, no credential in the URL. */
    static URI check(String url) {
        URI uri;
        try {
            uri = URI.create(url);
        } catch (IllegalArgumentException | NullPointerException e) {
            throw new IllegalArgumentException("unreadable webhook URL");
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!scheme.equals("http") && !scheme.equals("https")) {
            throw new IllegalArgumentException("webhook scheme refused: " + scheme);
        }
        if (uri.getHost() == null || uri.getHost().isBlank()) {
            throw new IllegalArgumentException("webhook without a host");
        }
        if (uri.getRawUserInfo() != null) {
            throw new IllegalArgumentException("credentials in the webhook URL refused");
        }
        return uri;
    }

    /**
     * HttpClient 5 resolver (the 5.x {@code DnsResolver} is no longer functional: it also carries
     * {@code resolveCanonicalHostname}, and {@code resolve(host, port)} delegates by default to
     * {@link DnsResolver#resolve(String)}, which we override here).
     */
    static DnsResolver resolver(boolean allowPrivateNetworks) {
        return new SystemDefaultDnsResolver() {
            @Override
            public InetAddress[] resolve(String host) throws UnknownHostException {
                InetAddress[] addresses = super.resolve(host);
                if (!allowPrivateNetworks) {
                    for (InetAddress address : addresses) {
                        if (isInternal(address)) {
                            throw new UnknownHostException("webhook refused: " + host + " resolves to an internal address (" + address.getHostAddress() + ")");
                        }
                    }
                }
                return addresses;
            }
        };
    }

    /** Loopback, link-local, private networks (RFC 1918, ULA, CGNAT), null address, multicast. */
    static boolean isInternal(InetAddress address) {
        if (address.isLoopbackAddress() || address.isLinkLocalAddress() || address.isSiteLocalAddress()
                || address.isAnyLocalAddress() || address.isMulticastAddress()) {
            return true;
        }
        byte[] b = address.getAddress();
        if (address instanceof Inet6Address) {
            if ((b[0] & 0xfe) == 0xfc) {
                return true; // fc00::/7, unique local addresses
            }
            if (isMappedIpv4(b)) {
                try {
                    return isInternal(InetAddress.getByAddress(Arrays.copyOfRange(b, 12, 16)));
                } catch (UnknownHostException e) {
                    return true;
                }
            }
            return false;
        }
        int first = b[0] & 0xff;
        int second = b[1] & 0xff;
        return first == 0 || (first == 100 && second >= 64 && second <= 127); // 0/8, 100.64/10 (CGNAT)
    }

    private static boolean isMappedIpv4(byte[] b) {
        for (int i = 0; i < 10; i++) {
            if (b[i] != 0) {
                return false;
            }
        }
        return (b[10] & 0xff) == 0xff && (b[11] & 0xff) == 0xff;
    }
}
