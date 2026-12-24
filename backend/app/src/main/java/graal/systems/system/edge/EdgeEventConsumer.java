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
 * The consumer of device events (quorum queue {@code graal.edge.events}, binding
 * {@code graal.v1.*.*.evt.#}, consumed by all replicas), protocol v1 §3 and §4.2.
 *
 * <h2>What is checked, in order</h2>
 * <ol>
 *   <li>the routing key: exactly {@code graal.v1.<t>.<d>.evt};</li>
 *   <li>the device {@code <d>} of tenant {@code <t>} exists, is in {@code agent} mode and has a key;</li>
 *   <li>the envelope: {@code kid} = that of ITS key, signature valid on the received bytes;</li>
 *   <li>the message: {@code v = 1}, {@code id} UUID, {@code tenant} and {@code device} = those of the routing
 *       key — a device only speaks for itself;</li>
 *   <li>idempotence by {@code id} ({@code s_system.device_event}): a replayed event has no effect.</li>
 * </ol>
 * <p>A failure of 1 to 4: the event is IGNORED (WARN, counter), never replayed. A run designated by an
 * event must be a run OF THIS device: otherwise, ignored too.</p>
 *
 * <h2>Poisoned message (security review, 2026-10-19)</h2>
 * <p>A message that can NEVER be processed must not be requeued: it would block the
 * consumers of all tenants. So: {@code kind} validated BEFORE any write (the
 * {@code device_event.kind} column is a {@code VARCHAR(16)}); all times coming from the device ({@code at},
 * {@code t} of a log line) bounded to a window around the platform time; the time of an
 * event is that of the PLATFORM (the device's goes into the {@code device_at} metadata); and any
 * DATA or integrity error (SQLSTATE 22, 23, or a deterministic processing error) yields
 * {@link Outcome#IGNORED} — acknowledged, counted, WARN. Only a transient error (database unreachable,
 * timeout) propagates, bounded on the broker side by {@code x-delivery-limit} then the dead-letter.</p>
 */
@Slf4j
public class EdgeEventConsumer {

    /** What becomes of a received message. */
    public enum Outcome { PROCESSED, DUPLICATE, IGNORED }

    static final Pattern ROUTING_KEY = Pattern.compile("graal\\.v1\\.([A-Za-z0-9_-]{1,128})\\.([A-Za-z0-9_-]{1,128})\\.evt");
    static final int MAX_LINES_PER_BATCH = 5_000;
    static final int MAX_LINE_CHARS = 16 * 1024;
    static final int MAX_INFLATED_BYTES = 4 * 1024 * 1024;
    static final int MAX_RESULTS_CHARS = 64 * 1024;
    /** The event {@code kind}s of protocol v1 (§4.2); any other is ignored before writing anything. */
    static final java.util.Set<String> KINDS = java.util.Set.of("presence", "ack", "run", "log");
    /** The window of times coming from the device: beyond it, the time of receipt (store-and-forward: 30 d). */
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

    /** The number of events ignored (signature, kid, tenant, device, shape) since startup. */
    public long ignoredCount() {
        return this.ignored.get();
    }

    /** A message from the queue; TRANSIENT errors (database) propagate so that the broker redelivers it. */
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
                                    log.debug("Edge: event {} of device {} already processed", id, deviceId);
                                    return Mono.just(Outcome.DUPLICATE);
                                }
                                // Transient: the event becomes "never seen" again, the broker redelivers it.
                                // Poisoned: it stays seen — it is acknowledged further down, never replayed.
                                return dispatch(tenantId, device, kind, message)
                                        .onErrorResume(e -> isPoison(e) ? Mono.error(e)
                                                : this.store.forgetEvent(deviceId, id).then(Mono.error(e)));
                            });
                })
                .onErrorResume(EdgeEventConsumer::isPoison, e -> ignore("DATA_ERROR", routingKey, e.toString()));
    }

    /**
     * An error that will recur on every delivery: data refused by PostgreSQL (SQLSTATE class
     * {@code 22} "data exception", {@code 23} "integrity constraint violation"), a domain refusal
     * ({@link graal.systems.core.InternalException}), or a deterministic processing error. Everything else
     * (connection, timeout) is transient.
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

    /** {@code null} if the message is well formed and speaks for THIS device; otherwise the reason. */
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
            // Before any write: device_event.kind is a VARCHAR(16), a long kind failed there on
            // every delivery (poisoned message). An unknown kind is an additive evolution: ignored.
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
        log.warn("Edge: event ignored ({}) on {}: {}", reason, routingKey, detail);
        return Mono.just(Outcome.IGNORED);
    }

    Mono<Outcome> dispatch(String tenantId, Device device, String kind, JsonNode message) {
        JsonNode body = message.get("body");
        // The time of an event is that of the PLATFORM: the device's (free-running clock, replayable)
        // decides nothing, it is only kept as metadata, and only within the window.
        Instant at = this.clock.now();
        Long deviceAt = deviceAt(message, at);
        return switch (kind) {
            case "presence" -> presence(tenantId, device, body);
            case "ack" -> ack(tenantId, device, body, at);
            case "run" -> run(tenantId, device, body, at, deviceAt);
            case "log" -> log(tenantId, device, body);
            default -> {
                log.warn("Edge: event of unknown kind '{}' from device {}, ignored (additive evolution)", kind, device.getId());
                yield Mono.just(Outcome.IGNORED);
            }
        };
    }

    /** The device's {@code at} (Unix ms), if it is within the window around {@code now}; {@code null} otherwise. */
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
                        log.info("Edge: device {} lagging (generation {} applied, {} wanted): desired state sent again",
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
            log.warn("Edge: unreadable ack from device {} (message_id {}, outcome {}), ignored", device.getId(), messageId, outcome);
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
                        log.warn("Edge: device {} refused command {} ({}): {}", device.getId(), messageId, acked.kind(), reason);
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
            log.warn("Edge: unreadable run event from device {} (run {}, status {}), ignored", device.getId(), runId, status);
            return Mono.just(Outcome.IGNORED);
        }
        return ownRun(tenantId, device, runId)
                .flatMap(run -> {
                    if (graal.systems.system.RunStatuses.isTerminal(run.status())) {
                        // Security review (2026-10-19): a FINISHED run does not move anymore. A device that sends
                        // "complete" again with a new id reruns neither results nor triggers.
                        log.info("Edge: run {} already {}: event {} of device {} ignored", runId, run.status(), status, device.getId());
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
                    String message = "Device " + device.getId() + ": " + status + (extra.containsKey("reason") ? " (" + extra.get("reason") + ")" : "");
                    return this.runs.emit(tenantId, device.getId(), run, type, status, message, at, extra)
                            .thenReturn(Outcome.PROCESSED)
                            .defaultIfEmpty(Outcome.PROCESSED);
                })
                .defaultIfEmpty(Outcome.IGNORED);
    }

    /** The designated run, if it belongs to THIS device; empty (and WARN) otherwise. */
    private Mono<EdgeStore.RunRef> ownRun(String tenantId, Device device, String runId) {
        return this.store.run(tenantId, runId)
                .filter(run -> {
                    if (!device.getId().equals(run.deviceId())) {
                        this.ignored.incrementAndGet();
                        log.warn("Edge: device {} talks about run {}, which is not its own (device {}): ignored", device.getId(), runId, run.deviceId());
                        return false;
                    }
                    return true;
                })
                .switchIfEmpty(Mono.defer(() -> {
                    log.warn("Edge: run {} unknown (or belonging to another device) in tenant {}: event ignored", runId, tenantId);
                    return Mono.empty();
                }));
    }

    // ── log ─────────────────────────────────────────────────────────────────────────────────────

    private Mono<Outcome> log(String tenantId, Device device, JsonNode body) {
        String runId = body.path("run_id").isString() ? body.path("run_id").asString() : null;
        if (runId == null || !body.path("seq").isIntegralNumber()) {
            log.warn("Edge: unreadable log batch from device {}, ignored", device.getId());
            return Mono.just(Outcome.IGNORED);
        }
        long seq = body.path("seq").asLong();
        List<EdgeStore.LogLine> lines;
        try {
            lines = lines(body, this.clock.now());
        } catch (EdgeProtocolException e) {
            log.warn("Edge: log batch {} of run {} refused: {}", seq, runId, e.getMessage());
            return Mono.just(Outcome.IGNORED);
        }
        Instant now = this.clock.now();
        return ownRun(tenantId, device, runId)
                .flatMap(run -> {
                    if (run.endedAt() != null && now.isAfter(run.endedAt().plus(this.settings.lateLogs()))) {
                        // Security review (2026-10-19): past this delay after the end, nothing more is added to a run's
                        // log — a device does not fill the database with the log of a closed run.
                        log.warn("Edge: batch {} of run {} received more than {} after its end ({}): refused", seq, runId,
                                this.settings.lateLogs(), run.endedAt());
                        return Mono.just(Outcome.IGNORED);
                    }
                    return this.store.logUsage(tenantId, runId)
                            .flatMap(usage -> {
                                List<EdgeStore.LogLine> kept = capped(lines, this.settings.maxLogLines() - usage.lines(),
                                        this.settings.maxLogBytes() - usage.bytes());
                                if (kept.isEmpty()) {
                                    log.debug("Edge: log of run {} full ({} lines, {} bytes), batch {} discarded", runId, usage.lines(), usage.bytes(), seq);
                                    return Mono.just(Outcome.PROCESSED);
                                }
                                if (kept.size() < lines.size()) {
                                    log.warn("Edge: log of run {} capped ({} lines, {} bytes): {} lines of batch {} discarded",
                                            runId, this.settings.maxLogLines(), this.settings.maxLogBytes(), lines.size() - kept.size(), seq);
                                }
                                return this.store.appendLogs(tenantId, device.getId(), runId, seq, kept, now).thenReturn(Outcome.PROCESSED);
                            });
                })
                .defaultIfEmpty(Outcome.IGNORED);
    }

    /**
     * The beginning of the batch that fits in what is left: {@code roomLines} lines and
     * {@code roomBytes} bytes (UTF-8).
     */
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

    /** {@code lines: [{t, s, l}]}, or {@code enc: "gzip+base64", data} (a JSON array of these lines, or text). */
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

    /** {@code t} in Unix milliseconds (or in seconds if the value is small), or ISO 8601. */
    static Instant time(JsonNode t, Instant fallback) {
        Instant parsed = parsedTime(t);
        // Outside the window around the time of receipt (wrong device clock, forged value):
        // the time of receipt. A value outside the timestamptz range made the insert fail on
        // every delivery (poisoned message).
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
                    // A decompression bomb does not get through: the batch is refused.
                    throw new EdgeProtocolException("LOG_INVALID", "inflated batch larger than " + MAX_INFLATED_BYTES + " bytes");
                }
            }
            return out.toByteArray();
        } catch (IOException e) {
            throw new EdgeProtocolException("LOG_INVALID", "data is not gzip");
        }
    }

    /** Cut at {@code max} characters; a NUL (refused by PostgreSQL in a TEXT, SQLSTATE 22021) becomes U+FFFD. */
    static String abbreviate(String value, int max) {
        if (value == null) {
            return null;
        }
        String cut = value.length() <= max ? value : value.substring(0, max);
        return cut.indexOf('\u0000') < 0 ? cut : cut.replace('\u0000', '\uFFFD');
    }
}
