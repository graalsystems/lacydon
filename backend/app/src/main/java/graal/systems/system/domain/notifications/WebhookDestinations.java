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
 * Où un webhook de notification a le droit d'aller. L'URL est choisie par l'auteur du job et
 * appelée DEPUIS graal-api : sans garde, c'est une requête forgée côté serveur (SSRF) vers le réseau
 * du cluster — services internes, apiserver, métadonnées du nœud (169.254.169.254).
 *
 * <p>La garde porte sur les ADRESSES, à la résolution DNS de la connexion elle-même
 * ({@link #resolver}) : un nom public qui se résout vers une adresse privée est refusé, et le
 * client se connecte aux adresses vérifiées, pas à une seconde résolution (rebinding DNS).</p>
 *
 * <p>Graal est auto-hébergeable : un client peut viser un service de son propre réseau.
 * {@code graal.notifications.webhook.allow-private-networks=true} le permet, en connaissance de cause.</p>
 */
final class WebhookDestinations {

    private WebhookDestinations() {
    }

    /** {@code http} ou {@code https}, un hôte, pas d'identifiant dans l'URL. */
    static URI check(String url) {
        URI uri;
        try {
            uri = URI.create(url);
        } catch (IllegalArgumentException | NullPointerException e) {
            throw new IllegalArgumentException("URL de webhook illisible");
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!scheme.equals("http") && !scheme.equals("https")) {
            throw new IllegalArgumentException("schéma de webhook refusé : " + scheme);
        }
        if (uri.getHost() == null || uri.getHost().isBlank()) {
            throw new IllegalArgumentException("webhook sans hôte");
        }
        if (uri.getRawUserInfo() != null) {
            throw new IllegalArgumentException("identifiant dans l'URL du webhook refusé");
        }
        return uri;
    }

    /**
     * Résolveur de HttpClient 5 (le {@code DnsResolver} 5.x n'est plus fonctionnel : il porte aussi
     * {@code resolveCanonicalHostname}, et {@code resolve(host, port)} délègue par défaut à
     * {@link DnsResolver#resolve(String)}, que l'on surcharge ici).
     */
    static DnsResolver resolver(boolean allowPrivateNetworks) {
        return new SystemDefaultDnsResolver() {
            @Override
            public InetAddress[] resolve(String host) throws UnknownHostException {
                InetAddress[] addresses = super.resolve(host);
                if (!allowPrivateNetworks) {
                    for (InetAddress address : addresses) {
                        if (isInternal(address)) {
                            throw new UnknownHostException("webhook refusé : " + host + " se résout vers une adresse interne (" + address.getHostAddress() + ")");
                        }
                    }
                }
                return addresses;
            }
        };
    }

    /** Boucle locale, lien local, réseaux privés (RFC 1918, ULA, CGNAT), adresse nulle, multidiffusion. */
    static boolean isInternal(InetAddress address) {
        if (address.isLoopbackAddress() || address.isLinkLocalAddress() || address.isSiteLocalAddress()
                || address.isAnyLocalAddress() || address.isMulticastAddress()) {
            return true;
        }
        byte[] b = address.getAddress();
        if (address instanceof Inet6Address) {
            if ((b[0] & 0xfe) == 0xfc) {
                return true; // fc00::/7, adresses uniques locales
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
