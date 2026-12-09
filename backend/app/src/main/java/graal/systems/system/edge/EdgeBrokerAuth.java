package graal.systems.system.edge;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.core.date.InstantFactory;
import graal.systems.system.Device;
import graal.systems.system.DeviceModes;
import graal.systems.system.adapter.DeviceRepositoryAdapter;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * L'authentification et l'autorisation par sujet du broker (protocole v1 §5), déléguées à graal-api par
 * {@code rabbitmq_auth_backend_http} sur {@code /internal/edge/broker/{user,vhost,resource,topic}}.
 *
 * <ul>
 *   <li>{@code user} : nom = {@code <d>}, mot de passe = jeton court
 *       {@code GRAAL-EDGE-V1.<t>.<d>.<exp>.<nonce>.<base64url(sig)>}, {@code sig} = ECDSA P-256/SHA-256 de
 *       {@code GRAAL-EDGE-MQTT-V1\n<t>\n<d>\n<exp>\n<nonce>} par la clé DU device ; {@code exp} dans
 *       les 5 minutes ({@link #MAX_TOKEN_SECONDS}) ; nonce à usage UNIQUE par connexion
 *       ({@code s_system.edge_broker_nonce}, partagé par les répliques : RabbitMQ appelle {@code user} DEUX fois
 *       par CONNECT — authentification puis autorisation, deux entrées distinctes de {@code auth_cache} —, le
 *       même jeton passe donc {@link #NONCE_USES} fois dans les {@link #NONCE_WINDOW_SECONDS} s qui suivent sa
 *       première présentation, jamais au-delà) ; device en mode agent ;</li>
 *   <li>{@code client_id} = {@code graal-<d>} EXIGÉ sur {@code user}, {@code vhost}, {@code resource} et
 *       ({@code variable_map.client_id}) {@code topic} — banc E0, RabbitMQ 4.3.6 : il arrive sur les quatre ;
 *       sans lui, un device reprenait la session persistante d'un autre et lisait ses commandes en file ;</li>
 *   <li>{@code vhost} : le vhost configuré seulement ;</li>
 *   <li>{@code resource} : EXACTEMENT ce que le plugin MQTT demande (banc E0) — l'échange {@code amq.topic}
 *       en {@code read}/{@code write} (jamais {@code configure}), la file de session QoS 1
 *       {@code mqtt-subscription-graal-<d>qos1} et la file du Will différé {@code mqtt-will-graal-<d>} en
 *       {@code configure}/{@code read}/{@code write} ; rien d'autre (ni la file QoS 0 : QoS 1 partout, §1) ;</li>
 *   <li>{@code topic} : {@code read} sur {@code graal.v1.<t>.<d>.cmd}, {@code write} sur
 *       {@code graal.v1.<t>.<d>.evt}, sur {@code amq.topic} — tout le reste est refusé : autre device,
 *       autre locataire, joker ({@code #}, {@code *}), autre échange.</li>
 * </ul>
 * <p>Le compte AMQP de graal-api est un utilisateur INTERNE au broker, jamais délégué ici : ce backend ne
 * connaît que des devices.</p>
 */
@Slf4j
public class EdgeBrokerAuth {

    public static final String TOKEN_PREFIX = "GRAAL-EDGE-V1";
    static final Pattern PART = Pattern.compile("[A-Za-z0-9_-]{1,128}");
    static final Pattern NONCE = Pattern.compile("[A-Za-z0-9_-]{16,64}");
    /**
     * Durée de vie maximale d'un jeton broker (revue sécurité, 2026-10-19 : 5 min au lieu d'1 h). Un jeton
     * ne sert qu'à OUVRIR une connexion MQTT ; la session persiste au-delà de {@code exp}.
     */
    static final long MAX_TOKEN_SECONDS = 300;
    /** Présentations d'un même jeton admises : les deux appels {@code user} d'UN CONNECT (banc E0). */
    static final int NONCE_USES = 2;
    /** La fenêtre de ces présentations, depuis la première. */
    static final long NONCE_WINDOW_SECONDS = 30;
    static final long CLOCK_SKEW_SECONDS = 60;
    static final Set<String> RESOURCE_PERMISSIONS = Set.of("configure", "write", "read");

    private final EdgeStore store;
    private final DeviceRepositoryAdapter devices;
    private final EdgeSettings settings;
    private final InstantFactory clock;

    public EdgeBrokerAuth(EdgeStore store, DeviceRepositoryAdapter devices, EdgeSettings settings, InstantFactory clock) {
        this.store = store;
        this.devices = devices;
        this.settings = settings;
        this.clock = clock;
    }

    /** La réponse d'un appel du broker : {@code allow} ou {@code deny}. */
    public Mono<Boolean> decide(String path, Map<String, String> form) {
        return switch (path) {
            case "user" -> user(form.get("username"), form.get("password"), form.get("client_id"));
            case "vhost" -> vhost(form.get("username"), form.get("vhost"), form.get("client_id"));
            case "resource" -> resource(form.get("username"), form.get("vhost"), form.get("resource"), form.get("name"), form.get("permission"),
                    form.get("client_id"));
            case "topic" -> topic(form.get("username"), form.get("vhost"), form.get("resource"), form.get("name"),
                    form.get("permission"), form.get("routing_key"), form.get("variable_map.client_id"));
            default -> Mono.just(false);
        };
    }

    // ── user ────────────────────────────────────────────────────────────────────────────────────

    /** Le jeton découpé, s'il a la forme du §5 ; sinon {@code null}. */
    record Token(String tenant, String device, long exp, String nonce, byte[] sig) {
        String signed() {
            return EdgeCrypto.TOKEN_SIGNED_PREFIX + "\n" + tenant + "\n" + device + "\n" + exp + "\n" + nonce;
        }
    }

    static Token parse(String password) {
        if (password == null || password.length() > 1024) {
            return null;
        }
        String[] parts = password.split("\\.", -1);
        if (parts.length != 6 || !TOKEN_PREFIX.equals(parts[0]) || !PART.matcher(parts[1]).matches()
                || !PART.matcher(parts[2]).matches() || !NONCE.matcher(parts[4]).matches()) {
            return null;
        }
        long exp;
        try {
            exp = Long.parseLong(parts[3]);
        } catch (NumberFormatException e) {
            return null;
        }
        try {
            return new Token(parts[1], parts[2], exp, parts[4], Base64.getUrlDecoder().decode(parts[5]));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /**
     * @param clientId le {@code client_id} MQTT, que {@code rabbitmq_auth_backend_http} transmet au
     *                 {@code user_path} pour une connexion MQTT (absent pour AMQP : refus — un device ne parle
     *                 que MQTT, et le compte AMQP de graal-api est interne au broker)
     */
    public Mono<Boolean> user(String username, String password, String clientId) {
        Token token = parse(password);
        if (username == null || token == null || !token.device().equals(username)) {
            return deny("user", username, "malformed token, or token for another device");
        }
        if (clientId == null || !clientId.equals("graal-" + username)) {
            // Sans cette garde, un device prenait le client_id d'un autre : sa session persistante (ses
            // commandes en attente) et le Will de l'autre.
            return deny("user", username, "client_id " + clientId + " is not graal-" + username);
        }
        Instant instant = this.clock.now();
        long now = instant.getEpochSecond();
        if (token.exp() <= now || token.exp() > now + MAX_TOKEN_SECONDS + CLOCK_SKEW_SECONDS) {
            return deny("user", username, "token expired or valid for more than " + MAX_TOKEN_SECONDS + " s");
        }
        return agentDevice(token.tenant(), token.device())
                .flatMap(device -> {
                    if (!EdgeCrypto.verify(device.getPublicKey(), token.signed().getBytes(StandardCharsets.UTF_8), token.sig())) {
                        return deny("user", username, "token signature does not match the device key");
                    }
                    // Signature vérifiée d'abord : un inconnu n'écrit rien en base. Puis le nonce : les deux appels
                    // du même CONNECT passent, un rejeu plus tard (ou une troisième présentation) non.
                    return this.store.claimBrokerNonce(token.device(), token.nonce(), instant, instant.minusSeconds(NONCE_WINDOW_SECONDS),
                                    NONCE_USES, Instant.ofEpochSecond(token.exp()).plusSeconds(CLOCK_SKEW_SECONDS))
                            .flatMap(fresh -> fresh ? Mono.just(true) : deny("user", username, "token already used (nonce replayed)"));
                })
                .switchIfEmpty(Mono.defer(() -> deny("user", username, "no agent device " + token.device() + " in tenant " + token.tenant())));
    }

    private Mono<Device> agentDevice(String tenantId, String deviceId) {
        Tenant tenant = new Tenant();
        tenant.setId(tenantId);
        return this.devices.findDeviceById(tenant, deviceId)
                .filter(d -> DeviceModes.isAgent(d) && d.getPublicKey() != null);
    }

    /** Le locataire du device {@code username}, s'il existe en mode agent. */
    private Mono<String> tenantOf(String username) {
        if (username == null || !PART.matcher(username).matches()) {
            return Mono.empty();
        }
        return this.store.deviceTenant(username)
                .flatMap(tenantId -> agentDevice(tenantId, username).map(d -> tenantId));
    }

    // ── vhost, resource, topic ──────────────────────────────────────────────────────────────────

    private static boolean ownClient(String username, String clientId) {
        return username != null && clientId != null && clientId.equals("graal-" + username);
    }

    public Mono<Boolean> vhost(String username, String vhost, String clientId) {
        if (vhost == null || !vhost.equals(this.settings.vhost())) {
            return deny("vhost", username, "vhost " + vhost);
        }
        if (!ownClient(username, clientId)) {
            return deny("vhost", username, "client_id " + clientId + " is not graal-" + username);
        }
        return tenantOf(username).map(t -> true).switchIfEmpty(Mono.defer(() -> deny("vhost", username, "unknown device")));
    }

    public Mono<Boolean> resource(String username, String vhost, String resource, String name, String permission, String clientId) {
        if (vhost == null || !vhost.equals(this.settings.vhost()) || permission == null || !RESOURCE_PERMISSIONS.contains(permission)) {
            return deny("resource", username, resource + " " + name + " " + permission);
        }
        if (username == null || !PART.matcher(username).matches()) {
            return deny("resource", username, "bad username");
        }
        if (!ownClient(username, clientId)) {
            return deny("resource", username, "client_id " + clientId + " is not graal-" + username);
        }
        boolean allowed;
        if ("exchange".equals(resource)) {
            // Publier (write) et lier sa file de session (read) sur amq.topic ; jamais le déclarer ni un autre échange.
            allowed = EdgeSettings.EXCHANGE.equals(name) && !"configure".equals(permission);
        } else if ("queue".equals(resource)) {
            // Les files de session MQTT du SEUL client graal-<d> (plugin RabbitMQ MQTT) : abonnement QoS 0/1, Will différé.
            String client = "graal-" + username;
            allowed = name != null && (name.equals("mqtt-subscription-" + client + "qos1") || name.equals("mqtt-will-" + client));
        } else {
            allowed = false;
        }
        if (!allowed) {
            return deny("resource", username, resource + " " + name + " " + permission);
        }
        return tenantOf(username).map(t -> true).switchIfEmpty(Mono.defer(() -> deny("resource", username, "unknown device")));
    }

    public Mono<Boolean> topic(String username, String vhost, String resource, String name, String permission, String routingKey, String clientId) {
        if (vhost == null || !vhost.equals(this.settings.vhost()) || !"topic".equals(resource) || !EdgeSettings.EXCHANGE.equals(name)) {
            return deny("topic", username, resource + " " + name);
        }
        if (clientId == null || !clientId.equals("graal-" + username)) {
            // Refus par défaut (revue sécurité, 2026-10-19) : le plugin MQTT transmet toujours
            // variable_map.client_id ; son absence n'est pas une connexion de device.
            return deny("topic", username, "client_id " + clientId + " is not graal-" + username);
        }
        if (routingKey == null || routingKey.contains("#") || routingKey.contains("*")) {
            return deny("topic", username, "routing key " + routingKey);
        }
        return tenantOf(username)
                .flatMap(tenantId -> {
                    boolean allowed = ("read".equals(permission) && routingKey.equals(EdgeSettings.commandRoutingKey(tenantId, username)))
                            || ("write".equals(permission) && routingKey.equals(EdgeSettings.eventRoutingKey(tenantId, username)));
                    return allowed ? Mono.just(true) : deny("topic", username, permission + " " + routingKey);
                })
                .switchIfEmpty(Mono.defer(() -> deny("topic", username, "unknown device")));
    }

    private static Mono<Boolean> deny(String path, String username, String why) {
        log.info("Edge broker : refus {} pour {} — {}", path, username, why);
        return Mono.just(false);
    }

    /** Pour les tests : le jeton du §5 signé par {@code key}. */
    static String token(java.security.PrivateKey key, String tenant, String device, long exp, String nonce) {
        String signed = EdgeCrypto.TOKEN_SIGNED_PREFIX + "\n" + tenant + "\n" + device + "\n" + exp + "\n" + nonce;
        byte[] sig = EdgeCrypto.sign(key, signed.getBytes(StandardCharsets.UTF_8));
        return TOKEN_PREFIX + "." + tenant + "." + device + "." + exp + "." + nonce + "." + Base64.getUrlEncoder().withoutPadding().encodeToString(sig);
    }

    static Instant epoch(long seconds) {
        return Instant.ofEpochSecond(seconds);
    }
}
