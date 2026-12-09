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
 * Les routes de l'edge (protocole v1 §7) :
 * <ul>
 *   <li>{@code POST /api/v1/edge/enroll} — PUBLIQUE, corps et débit bornés comme {@code POST /devices}
 *       ({@code DeviceRegistrationBodyLimit}, {@code DeviceRegistrationRateLimit}) ;</li>
 *   <li>{@code GET /api/v1/edge/keys} et {@code GET /api/v1/edge/install.sh} — publiques, sans secret ;</li>
 *   <li>{@code POST /internal/edge/broker/{user,vhost,resource,topic}} — INTERNE : le contrat de
 *       {@code rabbitmq_auth_backend_http}. Hors contrat {@code /api/v1}. Refusée (404) dès qu'elle arrive
 *       par l'Ingress, reconnu à ses en-têtes de relais ({@code X-Real-IP}, que NGINX pose toujours,
 *       {@code X-Forwarded-For}, {@code Forwarded}) — la même garde que la façade Iceberg et les jetons de
 *       run du proxy MLflow ; l'Ingress la refuse aussi (chart, lot E3).</li>
 * </ul>
 * Mode agent coupé : 501 {@code feature_disabled} (règle 2), et {@code deny} pour le broker.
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
    /** La liste signée, gardée moins de 5 min (§7) : une signature par minute, pas par requête. */
    private final java.util.concurrent.atomic.AtomicReference<SignedKeys> signedKeys = new java.util.concurrent.atomic.AtomicReference<>();

    /** Un préfixe de registre inerte en shell et en sed : hôte[:port], chemin, `/` final facultatif. */
    static final Pattern SAFE_REGISTRY_PREFIX = Pattern.compile("[a-z0-9.-]+(:[0-9]{1,5})?(/[a-z0-9._-]+)*/?");
    /**
     * Le projet public des runtimes ({@code graal.runtime.public-image-prefix}) : la politique locale par défaut
     * d'un site ne laisse passer que lui. Vide (défaut, DP-1 2026-11-12 ; avant, le registre d'un exploitant écrit
     * dans le gabarit) : `allowed_registries: []`, tout run refusé jusqu'à ce que le site nomme ses registres.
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
            log.warn("graal.runtime.public-image-prefix ignoré pour la politique des sites edge : préfixe mal formé");
            prefix = "";
        }
        this.publicImagePrefix = prefix;
    }

    /** La liste YAML en ligne des registres de la politique par défaut : {@code []} ou {@code ["<préfixe>"]}. */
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
     * L'enveloppe §3 de la liste des clés (§3.1), plus le champ {@code keys} en clair (contrat additif,
     * ignoré par l'agent). Recalculée au plus une fois par {@link #KEYS_CACHE}.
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

    /** Arrivée par l'Ingress (en-têtes de relais) : la route interne n'existe pas pour l'extérieur. */
    static boolean relayed(ServerRequest request) {
        HttpHeaders headers = request.headers().asHttpHeaders();
        return headers.containsHeader("X-Real-IP") || headers.containsHeader("X-Forwarded-For")
                || headers.containsHeader("Forwarded") || headers.containsHeader("X-Forwarded-Host");
    }

    public Mono<ServerResponse> brokerDecision(ServerRequest request) {
        if (relayed(request)) {
            log.warn("Edge broker : {} appelée À TRAVERS un relais (en-têtes X-Real-IP / X-Forwarded-*) — refusée", request.path());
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
                    log.warn("Edge broker : décision {} impossible ({}) — refus", kind, e.toString());
                    return Mono.just(false);
                })
                .flatMap(allowed -> text(allowed ? "allow" : "deny"));
    }

    private static Mono<ServerResponse> text(String body) {
        return ServerResponse.ok().contentType(MediaType.TEXT_PLAIN).bodyValue(body);
    }
}
