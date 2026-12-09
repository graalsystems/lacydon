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
import tools.jackson.databind.JsonNode;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;

/**
 * Le consommateur des événements des devices (file quorum {@code graal.edge.events}, liaison
 * {@code graal.v1.*.*.evt.#}, consommée par toutes les répliques), protocole v1 §3 et §4.2.
 *
 * <h2>Ce qui est vérifié, dans l'ordre</h2>
 * <ol>
 *   <li>la clé de routage : exactement {@code graal.v1.<t>.<d>.evt} ;</li>
 *   <li>le device {@code <d>} du locataire {@code <t>} existe, est en mode {@code agent} et a une clé ;</li>
 *   <li>l'enveloppe : {@code kid} = celui de SA clé, signature valide sur les octets reçus ;</li>
 *   <li>le message : {@code v = 1}, {@code id} UUID, {@code tenant} et {@code device} = ceux de la clé de
 *       routage — un device ne parle que pour lui ;</li>
 *   <li>l'idempotence par {@code id} ({@code s_system.device_event}) : un événement rejoué n'a aucun effet.</li>
 * </ol>
 * <p>Un échec de 1 à 4 : l'événement est IGNORÉ (WARN, compteur), jamais rejoué. Un run désigné par un
 * événement doit être un run DE CE device : sinon, ignoré aussi.</p>
 *
 * <h2>Message empoisonné (revue sécurité, 2026-10-19)</h2>
 * <p>Un message qu'on ne pourra JAMAIS traiter ne doit pas être remis en file : il bloquerait les
 * consommateurs de tous les locataires. Donc : {@code kind} validé AVANT toute écriture (la colonne
 * {@code device_event.kind} est un {@code VARCHAR(16)}) ; toutes les heures venues du device ({@code at},
 * {@code t} d'une ligne de journal) bornées à une fenêtre autour de l'heure plateforme ; l'heure d'un
 * événement est celle de la PLATEFORME (celle du device va en métadonnée {@code device_at}) ; et toute
 * erreur de DONNÉES ou d'intégrité (SQLSTATE 22, 23, ou une erreur déterministe du traitement) rend
 * {@link Outcome#IGNORED} — acquitté, compté, WARN. Seule une erreur transitoire (base injoignable,
 * délai) remonte, bornée côté broker par {@code x-delivery-limit} puis la dead-letter.</p>
 */
@Slf4j
public class EdgeEventConsumer {

    /** Ce que devient un message reçu. */
    public enum Outcome { PROCESSED, DUPLICATE, IGNORED }

    static final Pattern ROUTING_KEY = Pattern.compile("graal\\.v1\\.([A-Za-z0-9_-]{1,128})\\.([A-Za-z0-9_-]{1,128})\\.evt");
    static final int MAX_LINES_PER_BATCH = 5_000;
    static final int MAX_LINE_CHARS = 16 * 1024;
    static final int MAX_INFLATED_BYTES = 4 * 1024 * 1024;
    static final int MAX_RESULTS_CHARS = 64 * 1024;
    /** Les {@code kind} d'événement du protocole v1 (§4.2) ; tout autre est ignoré avant d'écrire quoi que ce soit. */
    static final java.util.Set<String> KINDS = java.util.Set.of("presence", "ack", "run", "log");
    /** La fenêtre des heures venues du device : au-delà, l'heure de réception (store-and-forward : 30 j). */
    static final java.time.Duration PAST_WINDOW = java.time.Duration.ofDays(30);
    static final java.time.Duration FUTURE_WINDOW = java.time.Duration.ofHours(1);

    private final EdgeStore store;
    private final DeviceRepositoryAdapter devices;
    private final EdgeRunEvents runs;
    private final EdgeSettings settings;
    private final InstantFactory clock;
    private final Runnable wake;
    private final AtomicLong ignored = new AtomicLong();

    public EdgeEventConsumer(EdgeStore store, DeviceRepositoryAdapter devices, EdgeRunEvents runs, EdgeSettings settings,
                             InstantFactory clock, Runnable wake) {
        this.store = store;
        this.devices = devices;
        this.runs = runs;
        this.settings = settings;
        this.clock = clock;
        this.wake = wake == null ? () -> {
        } : wake;
    }

    /** Le nombre d'événements ignorés (signature, kid, locataire, device, forme) depuis le démarrage. */
    public long ignoredCount() {
        return this.ignored.get();
    }

    /** Un message de la file ; les erreurs TRANSITOIRES (base) remontent pour que le broker le redonne. */
    public Mono<Outcome> handle(String routingKey, byte[] body) {
        var key = routingKey == null ? null : ROUTING_KEY.matcher(routingKey);
        if (key == null || !key.matches()) {
            return ignore("ROUTING_KEY", routingKey, "not graal.v1.<tenant>.<device>.evt");
        }
        String tenantId = key.group(1);
        String deviceId = key.group(2);
        EdgeEnvelope envelope;
        try {
            envelope = EdgeEnvelope.parse(body);
        } catch (EdgeProtocolException e) {
            return ignore(e.reason(), routingKey, e.getMessage());
        }
        Tenant tenant = new Tenant();
        tenant.setId(tenantId);
        return this.devices.findDeviceById(tenant, deviceId)
                .map(java.util.Optional::of)
                .defaultIfEmpty(java.util.Optional.empty())
                .flatMap(found -> {
                    if (found.isEmpty() || !DeviceModes.isAgent(found.get()) || found.get().getPublicKey() == null) {
                        return ignore("UNKNOWN_DEVICE", routingKey, "no agent device with a key under this tenant");
                    }
                    Device device = found.get();
                    String kid;
                    try {
                        kid = EdgeCrypto.kid(device.getPublicKey());
                    } catch (IllegalArgumentException e) {
                        return ignore("UNKNOWN_DEVICE", routingKey, "the device key is not P-256");
                    }
                    if (!kid.equals(envelope.kid())) {
                        return ignore("KID_MISMATCH", routingKey, "kid " + envelope.kid() + " is not the device's");
                    }
                    if (!EdgeCrypto.verify(device.getPublicKey(), envelope.payload(), envelope.sig())) {
                        return ignore("BAD_SIGNATURE", routingKey, "signature does not match the payload");
                    }
                    JsonNode message = EdgeJson.read(envelope.payload());
                    String refusal = messageRefusal(message, tenantId, deviceId);
                    if (refusal != null) {
                        return ignore("MESSAGE_INVALID", routingKey, refusal);
                    }
                    String id = message.get("id").asString();
                    String kind = message.get("kind").asString();
                    Instant now = this.clock.now();
                    return this.store.claimEvent(tenantId, deviceId, id, kind, now)
                            .flatMap(fresh -> {
                                if (!fresh) {
                                    log.debug("Edge : événement {} du device {} déjà traité", id, deviceId);
                                    return Mono.just(Outcome.DUPLICATE);
                                }
                                // Transitoire : l'événement redevient « jamais vu », le broker le redonne.
                                // Empoisonné : il reste vu — il est acquitté plus bas, jamais rejoué.
                                return dispatch(tenantId, device, kind, message)
                                        .onErrorResume(e -> isPoison(e) ? Mono.error(e)
                                                : this.store.forgetEvent(deviceId, id).then(Mono.error(e)));
                            });
                })
                .onErrorResume(EdgeEventConsumer::isPoison, e -> ignore("DATA_ERROR", routingKey, e.toString()));
    }

    /**
     * Une erreur qui se reproduira à chaque livraison : données refusées par PostgreSQL (SQLSTATE classe
     * {@code 22} « data exception », {@code 23} « integrity constraint violation »), refus du domaine
     * ({@link graal.systems.core.InternalException}), ou erreur déterministe du traitement. Tout le reste
     * (connexion, délai) est transitoire.
     */
    static boolean isPoison(Throwable error) {
        for (Throwable t = error; t != null; t = t.getCause() == t ? null : t.getCause()) {
            if (t instanceof io.r2dbc.spi.R2dbcException r2dbc && r2dbc.getSqlState() != null) {
                String state = r2dbc.getSqlState();
                return state.startsWith("22") || state.startsWith("23");
            }
            if (t instanceof org.springframework.dao.DataIntegrityViolationException
                    || t instanceof graal.systems.core.InternalException
                    || t instanceof EdgeProtocolException
                    || t instanceof IllegalArgumentException
                    || t instanceof java.time.DateTimeException
                    || t instanceof ArithmeticException
                    || t instanceof ClassCastException
                    || t instanceof NullPointerException
                    || t instanceof tools.jackson.core.JacksonException) {
                return true;
            }
        }
        return false;
    }

    /** {@code null} si le message est bien formé et parle pour CE device ; la raison sinon. */
    static String messageRefusal(JsonNode message, String tenantId, String deviceId) {
        if (message == null || !message.isObject()) {
            return "payload is not a JSON object";
        }
        JsonNode v = message.get("v");
        if (v == null || !v.isIntegralNumber() || v.asInt() != EdgeMessages.VERSION) {
            return "v must be 1";
        }
        JsonNode id = message.get("id");
        if (id == null || !id.isString() || !isUuid(id.asString())) {
            return "id must be a UUID";
        }
        JsonNode kind = message.get("kind");
        if (kind == null || !kind.isString()) {
            return "kind is required";
        }
        if (!KINDS.contains(kind.asString())) {
            // Avant toute écriture : device_event.kind est un VARCHAR(16), un kind long y échouait à
            // chaque livraison (message empoisonné). Un kind inconnu est une évolution additive : ignoré.
            return "kind '" + abbreviate(kind.asString(), 32) + "' is not one of " + KINDS.stream().sorted().toList();
        }
        if (!tenantId.equals(text(message, "tenant")) || !deviceId.equals(text(message, "device"))) {
            return "tenant and device must be those of the topic";
        }
        JsonNode body = message.get("body");
        if (body == null || !body.isObject()) {
            return "body must be an object";
        }
        return null;
    }

    static boolean isUuid(String value) {
        try {
            UUID.fromString(value);
            return value.length() == 36;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node == null ? null : node.get(field);
        return value != null && value.isString() ? value.asString() : null;
    }

    private Mono<Outcome> ignore(String reason, String routingKey, String detail) {
        this.ignored.incrementAndGet();
        log.warn("Edge : événement ignoré ({}) sur {} : {}", reason, routingKey, detail);
        return Mono.just(Outcome.IGNORED);
    }

    Mono<Outcome> dispatch(String tenantId, Device device, String kind, JsonNode message) {
        JsonNode body = message.get("body");
        // L'heure d'un événement est celle de la PLATEFORME : celle du device (horloge libre, rejouable)
        // ne décide de rien, elle n'est gardée qu'en métadonnée, et seulement dans la fenêtre.
        Instant at = this.clock.now();
        Long deviceAt = deviceAt(message, at);
        return switch (kind) {
            case "presence" -> presence(tenantId, device, body);
            case "ack" -> ack(tenantId, device, body, at);
            case "run" -> run(tenantId, device, body, at, deviceAt);
            case "log" -> log(tenantId, device, body);
            default -> {
                log.warn("Edge : événement de kind inconnu « {} » du device {}, ignoré (évolution additive)", kind, device.getId());
                yield Mono.just(Outcome.IGNORED);
            }
        };
    }

    /** {@code at} du device (ms Unix), s'il est dans la fenêtre autour de {@code now} ; {@code null} sinon. */
    static Long deviceAt(JsonNode message, Instant now) {
        JsonNode at = message.get("at");
        if (at == null || !at.isIntegralNumber() || !at.canConvertToLong()) {
            return null;
        }
        long ms = at.asLong();
        return within(ms, now) ? ms : null;
    }

    static boolean within(long epochMilli, Instant now) {
        long low = now.minus(PAST_WINDOW).toEpochMilli();
        long high = now.plus(FUTURE_WINDOW).toEpochMilli();
        return epochMilli >= low && epochMilli <= high;
    }

    // ── presence ────────────────────────────────────────────────────────────────────────────────

    private Mono<Outcome> presence(String tenantId, Device device, JsonNode body) {
        boolean online = body.path("online").asBoolean(false);
        String version = body.path("agent_version").isString() ? abbreviate(body.path("agent_version").asString(), 64) : null;
        long applied = body.path("generation_applied").isIntegralNumber() ? body.path("generation_applied").asLong() : 0L;
        Instant now = this.clock.now();
        return this.store.presence(tenantId, device.getId(), online, version, now)
                .flatMap(desiredGeneration -> {
                    if (online && desiredGeneration != null && desiredGeneration > applied) {
                        log.info("Edge : device {} en retard (génération {} appliquée, {} voulue) : état désiré renvoyé",
                                device.getId(), applied, desiredGeneration);
                        return this.store.enqueueDesiredIfNone(tenantId, device.getId(), UUID.randomUUID().toString(), now)
                                .doOnNext(n -> this.wake.run())
                                .thenReturn(Outcome.PROCESSED);
                    }
                    return Mono.just(Outcome.PROCESSED);
                })
                .defaultIfEmpty(Outcome.PROCESSED);
    }

    // ── ack ─────────────────────────────────────────────────────────────────────────────────────

    private Mono<Outcome> ack(String tenantId, Device device, JsonNode body, Instant at) {
        String messageId = body.path("message_id").isString() ? body.path("message_id").asString() : null;
        String outcome = body.path("outcome").isString() ? body.path("outcome").asString() : null;
        String reason = body.path("reason").isString() ? abbreviate(body.path("reason").asString(), 512) : null;
        if (messageId == null || outcome == null || !List.of("accepted", "rejected", "duplicate", "expired").contains(outcome)) {
            log.warn("Edge : ack illisible du device {} (message_id {}, outcome {}), ignoré", device.getId(), messageId, outcome);
            return Mono.just(Outcome.IGNORED);
        }
        return this.store.ack(tenantId, device.getId(), messageId, outcome, reason, this.clock.now())
                .flatMap(acked -> {
                    if (EdgeMessages.RUN.equals(acked.kind()) && ("rejected".equals(outcome) || "expired".equals(outcome)) && acked.runId() != null) {
                        String code = "rejected".equals(outcome) ? EdgeRunEvents.RUN_REJECTED : EdgeRunEvents.RUN_EXPIRED;
                        return this.store.run(tenantId, acked.runId())
                                .flatMap(run -> this.runs.fail(tenantId, device.getId(), run, code, reason, at))
                                .thenReturn(Outcome.PROCESSED);
                    }
                    if ("rejected".equals(outcome)) {
                        log.warn("Edge : le device {} a refusé la commande {} ({}) : {}", device.getId(), messageId, acked.kind(), reason);
                    }
                    return Mono.just(Outcome.PROCESSED);
                })
                .defaultIfEmpty(Outcome.PROCESSED);
    }

    // ── run ─────────────────────────────────────────────────────────────────────────────────────

    private Mono<Outcome> run(String tenantId, Device device, JsonNode body, Instant at, Long deviceAt) {
        String runId = body.path("run_id").isString() ? body.path("run_id").asString() : null;
        String status = body.path("status").isString() ? body.path("status").asString() : null;
        String type = status == null ? null : switch (status) {
            case "running" -> "started";
            case "complete" -> "complete";
            case "failed" -> "failed";
            case "killed" -> "killed";
            default -> null;
        };
        if (runId == null || type == null) {
            log.warn("Edge : événement run illisible du device {} (run {}, statut {}), ignoré", device.getId(), runId, status);
            return Mono.just(Outcome.IGNORED);
        }
        return ownRun(tenantId, device, runId)
                .flatMap(run -> {
                    if (graal.systems.system.RunStatuses.isTerminal(run.status())) {
                        // Revue sécurité (2026-10-19) : un run FINI ne bouge plus. Un device qui renvoie
                        // « complete » avec un nouvel id ne relance ni résultats ni déclencheurs.
                        log.info("Edge : run {} déjà {} : événement {} du device {} ignoré", runId, run.status(), status, device.getId());
                        return Mono.just(Outcome.IGNORED);
                    }
                    Map<String, Object> extra = new LinkedHashMap<>();
                    if (deviceAt != null) {
                        extra.put("device_at", deviceAt);
                    }
                    if (body.path("reason").isString()) {
                        extra.put("reason", abbreviate(body.path("reason").asString(), 512));
                    }
                    if (body.path("exit_code").isIntegralNumber()) {
                        extra.put("exit_code", body.path("exit_code").asInt());
                    }
                    JsonNode results = body.get("results");
                    if (results != null && results.isObject() && results.toString().length() <= MAX_RESULTS_CHARS) {
                        extra.put("results", EdgeJson.MAPPER.convertValue(results, LinkedHashMap.class));
                    }
                    String message = "Device " + device.getId() + " : " + status + (extra.containsKey("reason") ? " (" + extra.get("reason") + ")" : "");
                    return this.runs.emit(tenantId, device.getId(), run, type, status, message, at, extra)
                            .thenReturn(Outcome.PROCESSED)
                            .defaultIfEmpty(Outcome.PROCESSED);
                })
                .defaultIfEmpty(Outcome.IGNORED);
    }

    /** Le run désigné, s'il appartient à CE device ; vide (et WARN) sinon. */
    private Mono<EdgeStore.RunRef> ownRun(String tenantId, Device device, String runId) {
        return this.store.run(tenantId, runId)
                .filter(run -> {
                    if (!device.getId().equals(run.deviceId())) {
                        this.ignored.incrementAndGet();
                        log.warn("Edge : le device {} parle du run {} qui n'est pas le sien (device {}) : ignoré", device.getId(), runId, run.deviceId());
                        return false;
                    }
                    return true;
                })
                .switchIfEmpty(Mono.defer(() -> {
                    log.warn("Edge : run {} inconnu (ou d'un autre device) dans le locataire {} : événement ignoré", runId, tenantId);
                    return Mono.empty();
                }));
    }

    // ── log ─────────────────────────────────────────────────────────────────────────────────────

    private Mono<Outcome> log(String tenantId, Device device, JsonNode body) {
        String runId = body.path("run_id").isString() ? body.path("run_id").asString() : null;
        if (runId == null || !body.path("seq").isIntegralNumber()) {
            log.warn("Edge : lot de journal illisible du device {}, ignoré", device.getId());
            return Mono.just(Outcome.IGNORED);
        }
        long seq = body.path("seq").asLong();
        List<EdgeStore.LogLine> lines;
        try {
            lines = lines(body, this.clock.now());
        } catch (EdgeProtocolException e) {
            log.warn("Edge : lot de journal {} du run {} refusé : {}", seq, runId, e.getMessage());
            return Mono.just(Outcome.IGNORED);
        }
        Instant now = this.clock.now();
        return ownRun(tenantId, device, runId)
                .flatMap(run -> {
                    if (run.endedAt() != null && now.isAfter(run.endedAt().plus(this.settings.lateLogs()))) {
                        // Revue sécurité (2026-10-19) : passé ce délai après la fin, plus rien ne s'ajoute au
                        // journal d'un run — un device ne remplit pas la base avec le journal d'un run clos.
                        log.warn("Edge : lot {} du run {} reçu plus de {} après sa fin ({}) : refusé", seq, runId,
                                this.settings.lateLogs(), run.endedAt());
                        return Mono.just(Outcome.IGNORED);
                    }
                    return this.store.logUsage(tenantId, runId)
                            .flatMap(usage -> {
                                List<EdgeStore.LogLine> kept = capped(lines, this.settings.maxLogLines() - usage.lines(),
                                        this.settings.maxLogBytes() - usage.bytes());
                                if (kept.isEmpty()) {
                                    log.debug("Edge : journal du run {} plein ({} lignes, {} octets), lot {} écarté", runId, usage.lines(), usage.bytes(), seq);
                                    return Mono.just(Outcome.PROCESSED);
                                }
                                if (kept.size() < lines.size()) {
                                    log.warn("Edge : journal du run {} plafonné ({} lignes, {} octets) : {} lignes du lot {} écartées",
                                            runId, this.settings.maxLogLines(), this.settings.maxLogBytes(), lines.size() - kept.size(), seq);
                                }
                                return this.store.appendLogs(tenantId, device.getId(), runId, seq, kept, now).thenReturn(Outcome.PROCESSED);
                            });
                })
                .defaultIfEmpty(Outcome.IGNORED);
    }

    /** Le début du lot qui tient dans ce qui reste : {@code roomLines} lignes et {@code roomBytes} octets (UTF-8). */
    static List<EdgeStore.LogLine> capped(List<EdgeStore.LogLine> lines, long roomLines, long roomBytes) {
        List<EdgeStore.LogLine> kept = new ArrayList<>();
        long bytes = 0;
        for (EdgeStore.LogLine line : lines) {
            if (kept.size() >= roomLines) {
                break;
            }
            bytes += line.line().getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
            if (bytes > roomBytes) {
                break;
            }
            kept.add(line);
        }
        return kept;
    }

    /** {@code lines: [{t, s, l}]}, ou {@code enc: "gzip+base64", data} (un tableau JSON de ces lignes, ou du texte). */
    static List<EdgeStore.LogLine> lines(JsonNode body, Instant now) {
        JsonNode items = body.get("lines");
        if (items == null && "gzip+base64".equals(body.path("enc").asString(""))) {
            byte[] inflated = inflate(body.path("data").asString(""));
            JsonNode parsed = EdgeJson.read(inflated);
            if (parsed != null && parsed.isArray()) {
                items = parsed;
            } else if (parsed != null && parsed.isObject() && parsed.get("lines") != null) {
                items = parsed.get("lines");
            } else {
                List<EdgeStore.LogLine> out = new ArrayList<>();
                for (String line : new String(inflated, java.nio.charset.StandardCharsets.UTF_8).split("\n", -1)) {
                    if (out.size() >= MAX_LINES_PER_BATCH) {
                        break;
                    }
                    if (!line.isEmpty()) {
                        out.add(new EdgeStore.LogLine(now, null, abbreviate(line, MAX_LINE_CHARS)));
                    }
                }
                return out;
            }
        }
        if (items == null || !items.isArray()) {
            throw new EdgeProtocolException("LOG_INVALID", "lines (array) or enc=gzip+base64 with data is required");
        }
        List<EdgeStore.LogLine> out = new ArrayList<>();
        for (JsonNode item : items) {
            if (out.size() >= MAX_LINES_PER_BATCH) {
                break;
            }
            if (item.isString()) {
                out.add(new EdgeStore.LogLine(now, null, abbreviate(item.asString(), MAX_LINE_CHARS)));
                continue;
            }
            if (!item.isObject()) {
                continue;
            }
            String line = item.path("l").isString() ? item.path("l").asString() : item.path("l").toString();
            String stream = item.path("s").isString() ? abbreviate(item.path("s").asString(), 16) : null;
            out.add(new EdgeStore.LogLine(time(item.get("t"), now), stream, abbreviate(line, MAX_LINE_CHARS)));
        }
        return out;
    }

    /** {@code t} en millisecondes Unix (ou en secondes si la valeur est petite), ou ISO 8601. */
    static Instant time(JsonNode t, Instant fallback) {
        Instant parsed = parsedTime(t);
        // Hors de la fenêtre autour de l'heure de réception (horloge du device fausse, valeur forgée) :
        // l'heure de réception. Une valeur hors de la plage de timestamptz faisait échouer l'insertion à
        // chaque livraison (message empoisonné).
        return parsed == null || parsed.isBefore(fallback.minus(PAST_WINDOW)) || parsed.isAfter(fallback.plus(FUTURE_WINDOW))
                ? fallback : parsed;
    }

    private static Instant parsedTime(JsonNode t) {
        if (t == null) {
            return null;
        }
        try {
            if (t.isNumber()) {
                double value = t.asDouble();
                if (!Double.isFinite(value) || value <= 0 || value > 1e15) {
                    return null;
                }
                return value < 1e11 ? Instant.ofEpochMilli((long) (value * 1000)) : Instant.ofEpochMilli((long) value);
            }
            if (t.isString()) {
                return Instant.parse(t.asString());
            }
        } catch (DateTimeParseException | ArithmeticException e) {
            return null;
        }
        return null;
    }

    static byte[] inflate(String base64) {
        byte[] compressed;
        try {
            compressed = Base64.getDecoder().decode(base64);
        } catch (IllegalArgumentException e) {
            throw new EdgeProtocolException("LOG_INVALID", "data is not base64");
        }
        try (InputStream in = new GZIPInputStream(new java.io.ByteArrayInputStream(compressed))) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int n;
            while ((n = in.read(buffer)) > 0) {
                out.write(buffer, 0, n);
                if (out.size() > MAX_INFLATED_BYTES) {
                    // Une bombe de décompression ne passe pas : le lot est refusé.
                    throw new EdgeProtocolException("LOG_INVALID", "inflated batch larger than " + MAX_INFLATED_BYTES + " bytes");
                }
            }
            return out.toByteArray();
        } catch (IOException e) {
            throw new EdgeProtocolException("LOG_INVALID", "data is not gzip");
        }
    }

    /** Coupé à {@code max} caractères ; un NUL (refusé par PostgreSQL dans un TEXT, SQLSTATE 22021) devient U+FFFD. */
    static String abbreviate(String value, int max) {
        if (value == null) {
            return null;
        }
        String cut = value.length() <= max ? value : value.substring(0, max);
        return cut.indexOf('\u0000') < 0 ? cut : cut.replace('\u0000', '\uFFFD');
    }
}
