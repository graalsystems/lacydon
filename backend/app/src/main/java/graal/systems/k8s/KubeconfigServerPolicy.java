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
 * Où un ADMINISTRATEUR DE LOCATAIRE peut envoyer graal-api par le kubeconfig de son infrastructure
 * privée (2026-10-23). L'administrateur de la plateforme n'y est pas soumis. Rejouée à chaque construction
 * du client d'une cible non fiable, avec épinglage de l'adresse ({@link #pin}, 2026-10-24).
 *
 * <p>{@link KubeconfigPolicy} refuse ce qui fait exécuter ou lire quelque chose dans graal-api ; elle
 * ne dit rien de l'ADRESSE. Or graal-api se connecte à l'apiserver du kubeconfig à chaque run, à chaque
 * nettoyage, au suivi des événements : un {@code server} qui vise le service low-code, Keycloak,
 * {@code 169.254.169.254} ou le réseau interne ferait de lui une sonde SSRF (même raisonnement que
 * {@code DeviceApiserverPolicy}, ADR 0027). Pour CHAQUE {@code clusters[].cluster.server} :</p>
 * <ul>
 *   <li>soit l'URL est, à l'identique, dans {@code graal.infrastructures.kubeconfig.allowed-servers}
 *       (liste d'URL séparées par des virgules, VIDE par défaut ; le chart peut y mettre l'apiserver du
 *       cluster de la plateforme, pour qu'un locataire vise un autre namespace du même cluster) ;</li>
 *   <li>soit elle est en {@code https://} et son hôte passe {@link DestinationPolicy#STRICT} (ADR 0070 :
 *       ni nom interne, ni adresse privée, de bouclage, lien local, CGNAT… après résolution).</li>
 * </ul>
 * <p><b>Limite connue — rebinding DNS</b> : comme pour les connexions de données, le nom est résolu ici
 * puis à nouveau par le client ; la défense qui fait foi reste la NetworkPolicy d'egress de graal-api.</p>
 */
@Component
public class KubeconfigServerPolicy {

    public static final String ALLOWED_SERVERS_PROPERTY = "graal.infrastructures.kubeconfig.allowed-servers";

    /** La seule raison d'un hôte refusé, qu'il ne se résolve pas ou que son adresse soit interdite (pas d'oracle DNS). */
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

    /** Sans liste blanche, résolution DNS réelle : l'état par défaut. */
    public static KubeconfigServerPolicy closed() {
        return new KubeconfigServerPolicy("", DestinationPolicy.DNS);
    }

    private static String normalize(String url) {
        return StringUtils.removeEnd(StringUtils.trimToEmpty(url), "/");
    }

    /** Un refus : l'adresse fautive et sa raison (texte fixe, sans adresse résolue). */
    public record Refusal(String server, String reason) {
    }

    /** Le premier {@code server} refusé du kubeconfig (contenu YAML déjà admis par {@link KubeconfigPolicy}), ou vide. */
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

    /** L'adresse validée d'un apiserver, à laquelle le client se connecte (le nom TLS reste celui de l'URL). */
    public record Pin(String host, InetAddress address) {
        /** La ligne du fichier {@code hosts} que le résolveur Vert.x du client lira. */
        public String hostsLine() {
            return this.address.getHostAddress() + " " + this.host + "\n";
        }
    }

    /** Refus d'un apiserver à la construction d'un client : la raison est un texte fixe. */
    public static final class RefusedServerException extends IllegalArgumentException {
        public RefusedServerException(String reason) {
            super(reason);
        }
    }

    /**
     * Rejoue la règle pour l'apiserver d'un client et rend l'adresse à épingler (2026-10-24, rebinding DNS) :
     * le nom est résolu UNE fois, chaque adresse est vérifiée ({@link DestinationPolicy#isForbidden}, sauf
     * URL de la liste blanche), et le client se connectera à la première — jamais à une nouvelle réponse
     * du DNS. Une IP littérale s'épingle à elle-même.
     *
     * @throws RefusedServerException si l'apiserver n'est pas permis ou ne se résout pas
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
            // Contre-revue (G) : UNE raison pour « ne se résout pas » et « adresse interdite » — sinon la réponse dit
            // au locataire si un nom existe dans le DNS de la plateforme.
            return Optional.of(NOT_ALLOWED);
        }
        return Optional.empty();
    }
}
