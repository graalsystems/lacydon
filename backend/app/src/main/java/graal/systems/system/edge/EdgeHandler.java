package graal.systems.system.edge;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.common.FreemarkerRenderer;
import graal.systems.core.FeatureDisabledException;
import graal.systems.core.date.InstantFactory;
import graal.systems.system.StandardErrorCodes;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;

import java.net.URI;
import java.util.HashMap;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * The edge routes (protocol v1 §7):
 * <ul>
 *   <li>{@code POST /api/v1/edge/enroll} — PUBLIC, body and rate bounded like {@code POST /devices}
 *       ({@code DeviceRegistrationBodyLimit}, {@code DeviceRegistrationRateLimit});</li>
 *   <li>{@code GET /api/v1/edge/keys} and {@code GET /api/v1/edge/install.sh} — public, without secrets;</li>
 *   <li>{@code POST /internal/edge/broker/{user,vhost,resource,topic}} — INTERNAL: the contract of
 *       {@code rabbitmq_auth_backend_http}. Outside the {@code /api/v1} contract. Refused (404) as soon as it
 *       arrives
 *       through the Ingress, recognized by its forwarding headers ({@code X-Real-IP}, which NGINX always sets,
 *       {@code X-Forwarded-For}, {@code Forwarded}) — the same guard as the Iceberg facade and the run
 *       tokens of the MLflow proxy; the Ingress refuses it too (chart, lot E3).</li>
 * </ul>
 * Agent mode disabled: 501 {@code feature_disabled} (rule 2), and {@code deny} for the broker.
 */
@Slf4j
public class EdgeHandler {

    public static final String PREFIX = "/api/v1/edge";
    public static final String BROKER_PREFIX = "/internal/edge/broker";
    static final Pattern SAFE_URL = Pattern.compile("https?://[A-Za-z0-9.:\\[\\]_-]+(/[A-Za-z0-9._~/-]*)?");

    private final EdgeEnrollment enrollment;
    private final EdgeKeys keys;
    private final EdgeSettings settings;
    private final EdgeBrokerAuth broker;
    private final FreemarkerRenderer renderer;
    private final InstantFactory clock;
    /** The signed list, kept less than 5 min (§7): one signature per minute, not per request. */
    private final java.util.concurrent.atomic.AtomicReference<SignedKeys> signedKeys = new java.util.concurrent.atomic.AtomicReference<>();

    /** A registry prefix that is inert in shell and in sed: host[:port], path, optional trailing `/`. */
    static final Pattern SAFE_REGISTRY_PREFIX = Pattern.compile("[a-z0-9.-]+(:[0-9]{1,5})?(/[a-z0-9._-]+)*/?");
    /**
     * The public project of the runtimes ({@code graal.runtime.public-image-prefix}): the default local policy
     * of a site lets only it through. Empty (default, DP-1 2026-11-12; before, the registry of an operator written
     * in the template): `allowed_registries: []`, every run refused until the site names its registries.
     */
    private String publicImagePrefix = "";
    static final java.time.Duration KEYS_CACHE = java.time.Duration.ofMinutes(1);

    private record SignedKeys(java.time.Instant at, String body) {
    }

    public EdgeHandler(EdgeEnrollment enrollment, EdgeKeys keys, EdgeSettings settings, EdgeBrokerAuth broker, FreemarkerRenderer renderer,
                       InstantFactory clock) {
        this.enrollment = enrollment;
        this.keys = keys;
        this.settings = settings;
        this.broker = broker;
        this.renderer = renderer;
        this.clock = clock;
    }

    public void setPublicImagePrefix(String publicImagePrefix) {
        String prefix = publicImagePrefix == null ? "" : publicImagePrefix.strip();
        if (!prefix.isEmpty() && !SAFE_REGISTRY_PREFIX.matcher(prefix).matches()) {
            log.warn("graal.runtime.public-image-prefix ignored for the policy of the edge sites: malformed prefix");
            prefix = "";
        }
        this.publicImagePrefix = prefix;
    }

    /** The inline YAML list of the registries of the default policy: {@code []} or {@code ["<prefix>"]}. */
    String policyRegistries() {
        return this.publicImagePrefix.isEmpty() ? "[]" : "[\"" + this.publicImagePrefix + "\"]";
    }

    private boolean active() {
        return this.settings.enabled() && this.keys.active();
    }

    public Mono<ServerResponse> enroll(ServerRequest request) {
        return request.bodyToMono(byte[].class)
                .defaultIfEmpty(new byte[0])
                .flatMap(this.enrollment::enroll)
                .flatMap(body -> ServerResponse.created(URI.create("/api/v1/devices/" + body.get("device_id")))
                        .contentType(MediaType.APPLICATION_JSON)
                        .bodyValue(EdgeJson.writeString(body)));
    }

    public Mono<ServerResponse> keys(ServerRequest request) {
        if (!active()) {
            return Mono.error(new FeatureDisabledException("edge"));
        }
        return ServerResponse.ok().contentType(MediaType.APPLICATION_JSON)
                .header(HttpHeaders.CACHE_CONTROL, "max-age=60")
                .bodyValue(signedKeys());
    }

    /**
     * The §3 envelope of the key list (§3.1), plus the {@code keys} field in clear text (additive contract,
     * ignored by the agent). Recomputed at most once per {@link #KEYS_CACHE}.
     */
    String signedKeys() {
        java.time.Instant now = this.clock.now();
        SignedKeys cached = this.signedKeys.get();
        if (cached != null && !now.isBefore(cached.at()) && now.isBefore(cached.at().plus(KEYS_CACHE))) {
            return cached.body();
        }
        EdgeEnvelope envelope = this.keys.signedListing(java.util.UUID.randomUUID().toString(), now);
        Map<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("payload", java.util.Base64.getEncoder().encodeToString(envelope.payload()));
        body.put("sig", java.util.Base64.getEncoder().encodeToString(envelope.sig()));
        body.put("kid", envelope.kid());
        body.put("keys", this.keys.listing());
        String json = EdgeJson.writeString(body);
        this.signedKeys.set(new SignedKeys(now, json));
        return json;
    }

    public Mono<ServerResponse> installScript(ServerRequest request) {
        if (!active()) {
            return Mono.error(new FeatureDisabledException("edge"));
        }
        String api = this.settings.api().orElse(null);
        if (api == null || !SAFE_URL.matcher(api).matches()) {
            return Mono.error(StandardErrorCodes.EDGE_DISABLED.wrapAsException(
                    "graal.devices.api-endpoint (GRAAL_DEVICES_API_ENDPOINT) must be the https URL of the API as the sites reach it"));
        }
        Map<String, Object> model = new HashMap<>();
        model.put("api", api);
        model.put("agentImage", EdgeSettings.validAgentImage(this.settings.agentImage()));
        model.put("mqttUrl", this.settings.mqtt().orElse(""));
        model.put("policyRegistries", policyRegistries());
        String script = this.renderer.renderFromTemplateAsString("edge.install.sh.ftl", model).stripLeading();
        return ServerResponse.ok().contentType(new MediaType("text", "plain", java.nio.charset.StandardCharsets.UTF_8))
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .bodyValue(script);
    }

    /** Arrived through the Ingress (forwarding headers): the internal route does not exist to the outside. */
    static boolean relayed(ServerRequest request) {
        HttpHeaders headers = request.headers().asHttpHeaders();
        return headers.containsHeader("X-Real-IP") || headers.containsHeader("X-Forwarded-For")
                || headers.containsHeader("Forwarded") || headers.containsHeader("X-Forwarded-Host");
    }

    public Mono<ServerResponse> brokerDecision(ServerRequest request) {
        if (relayed(request)) {
            log.warn("Edge broker: {} called THROUGH a relay (X-Real-IP / X-Forwarded-* headers) — refused", request.path());
            return ServerResponse.status(HttpStatus.NOT_FOUND).build();
        }
        String kind = request.pathVariable("kind");
        if (!active()) {
            return text("deny");
        }
        return request.formData()
                .map(form -> {
                    Map<String, String> flat = new HashMap<>();
                    form.forEach((k, v) -> {
                        if (v != null && !v.isEmpty()) {
                            flat.put(k, v.getFirst());
                        }
                    });
                    return flat;
                })
                .flatMap(form -> this.broker.decide(kind, form))
                .onErrorResume(e -> {
                    log.warn("Edge broker: decision {} impossible ({}) — refused", kind, e.toString());
                    return Mono.just(false);
                })
                .flatMap(allowed -> text(allowed ? "allow" : "deny"));
    }

    private static Mono<ServerResponse> text(String body) {
        return ServerResponse.ok().contentType(MediaType.TEXT_PLAIN).bodyValue(body);
    }
}
