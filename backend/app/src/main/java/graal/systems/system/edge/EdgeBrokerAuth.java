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
 * The broker's authentication and per-topic authorization (protocol v1 §5), delegated to graal-api by
 * {@code rabbitmq_auth_backend_http} on {@code /internal/edge/broker/{user,vhost,resource,topic}}.
 *
 * <ul>
 *   <li>{@code user}: name = {@code <d>}, password = short token
 *       {@code GRAAL-EDGE-V1.<t>.<d>.<exp>.<nonce>.<base64url(sig)>}, {@code sig} = ECDSA P-256/SHA-256 of
 *       {@code GRAAL-EDGE-MQTT-V1\n<t>\n<d>\n<exp>\n<nonce>} by the device's OWN key; {@code exp} within
 *       5 minutes ({@link #MAX_TOKEN_SECONDS}); nonce used ONCE per connection
 *       ({@code s_system.edge_broker_nonce}, shared by the replicas: RabbitMQ calls {@code user} TWICE
 *       per CONNECT — authentication then authorization, two distinct entries of {@code auth_cache} —, so the
 *       same token passes {@link #NONCE_USES} times within the {@link #NONCE_WINDOW_SECONDS} s following its
 *       first presentation, never beyond); device in agent mode;</li>
 *   <li>{@code client_id} = {@code graal-<d>} REQUIRED on {@code user}, {@code vhost}, {@code resource} and
 *       ({@code variable_map.client_id}) {@code topic} — bench E0, RabbitMQ 4.3.6: it arrives on all four;
 *       without it, a device took over another's persistent session and read its queued commands;</li>
 *   <li>{@code vhost}: the configured vhost only;</li>
 *   <li>{@code resource}: EXACTLY what the MQTT plugin asks for (bench E0) — the {@code amq.topic} exchange
 *       in {@code read}/{@code write} (never {@code configure}), the QoS 1 session queue
 *       {@code mqtt-subscription-graal-<d>qos1} and the delayed Will queue {@code mqtt-will-graal-<d>} in
 *       {@code configure}/{@code read}/{@code write}; nothing else (nor the QoS 0 queue: QoS 1 everywhere,
 *       §1);</li>
 *   <li>{@code topic}: {@code read} on {@code graal.v1.<t>.<d>.cmd}, {@code write} on
 *       {@code graal.v1.<t>.<d>.evt}, on {@code amq.topic} — everything else is refused: another device,
 *       another tenant, a wildcard ({@code #}, {@code *}), another exchange.</li>
 * </ul>
 * <p>The AMQP account of graal-api is a user INTERNAL to the broker, never delegated here: this backend only
 * knows devices.</p>
 */
@Slf4j
public class EdgeBrokerAuth {

    public static final String TOKEN_PREFIX = "GRAAL-EDGE-V1";
    static final Pattern PART = Pattern.compile("[A-Za-z0-9_-]{1,128}");
    static final Pattern NONCE = Pattern.compile("[A-Za-z0-9_-]{16,64}");
    /**
     * Maximum lifetime of a broker token (security review, 2026-10-19: 5 min instead of 1 h). A token
     * only serves to OPEN an MQTT connection; the session persists beyond {@code exp}.
     */
    static final long MAX_TOKEN_SECONDS = 300;
    /** Presentations of the same token admitted: the two {@code user} calls of ONE CONNECT (bench E0). */
    static final int NONCE_USES = 2;
    /** The window of these presentations, from the first. */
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

    /** The response to a broker call: {@code allow} or {@code deny}. */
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

    /** The token split up, if it has the shape of §5; otherwise {@code null}. */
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
     * @param clientId the MQTT {@code client_id}, which {@code rabbitmq_auth_backend_http} passes to the
     *                 {@code user_path} for an MQTT connection (absent for AMQP: refusal — a device only speaks
     *                 MQTT, and the AMQP account of graal-api is internal to the broker)
     */
    public Mono<Boolean> user(String username, String password, String clientId) {
        Token token = parse(password);
        if (username == null || token == null || !token.device().equals(username)) {
            return deny("user", username, "malformed token, or token for another device");
        }
        if (clientId == null || !clientId.equals("graal-" + username)) {
            // Without this guard, a device took another's client_id: its persistent session (its
            // pending commands) and the other's Will.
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
                    // Signature checked first: a stranger writes nothing to the database. Then the nonce: the two calls
                    // of the same CONNECT pass, a later replay (or a third presentation) does not.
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

    /** The tenant of the device {@code username}, if it exists in agent mode. */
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
            // Publish (write) and bind its session queue (read) on amq.topic; never declare it or another exchange.
            allowed = EdgeSettings.EXCHANGE.equals(name) && !"configure".equals(permission);
        } else if ("queue".equals(resource)) {
            // The MQTT session queues of the client graal-<d> ONLY (RabbitMQ MQTT plugin): QoS 0/1 subscription,
            // delayed Will.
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
            // Refused by default (security review, 2026-10-19): the MQTT plugin always passes
            // variable_map.client_id; its absence is not a device connection.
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
        log.info("Edge broker: refused {} for {} — {}", path, username, why);
        return Mono.just(false);
    }

    /** For tests: the token of §5 signed by {@code key}. */
    static String token(java.security.PrivateKey key, String tenant, String device, long exp, String nonce) {
        String signed = EdgeCrypto.TOKEN_SIGNED_PREFIX + "\n" + tenant + "\n" + device + "\n" + exp + "\n" + nonce;
        byte[] sig = EdgeCrypto.sign(key, signed.getBytes(StandardCharsets.UTF_8));
        return TOKEN_PREFIX + "." + tenant + "." + device + "." + exp + "." + nonce + "." + Base64.getUrlEncoder().withoutPadding().encodeToString(sig);
    }

    static Instant epoch(long seconds) {
        return Instant.ofEpochSecond(seconds);
    }
}
