package graal.systems.system.edge;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.date.InstantFactory;
import lombok.extern.slf4j.Slf4j;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Schedulers;
import tools.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The publisher of the outbox (ADR 0085): takes the pending commands ({@link EdgeStore#claim},
 * {@code FOR UPDATE SKIP LOCKED} + lease: ONE publication even with two replicas), SIGNS them with the
 * platform's key of the moment, publishes them on {@code amq.topic} and marks them {@code sent}. Broker absent:
 * the command stays queued and goes later (exponential retry, capped at one minute).
 *
 * <p>The same round closes the {@code run} commands left without acknowledgement beyond {@code not_after}
 * (+ margin): the run goes {@code failed}, reason {@code RUN_EXPIRED}.</p>
 *
 * <p>Wake-up: immediate in the replica that has just stored a command ({@link #wake()}), otherwise every
 * {@code graal.edge.publisher.interval} (2 s) in each replica.</p>
 */
@Slf4j
public class EdgePublisher implements org.springframework.context.SmartLifecycle {

    static final int BATCH = 50;
    static final Duration LEASE = Duration.ofSeconds(30);
    static final Duration MAX_BACKOFF = Duration.ofMinutes(1);

    private final EdgeStore store;
    private final EdgeKeys keys;
    private final EdgeTransport transport;
    private final EdgeSettings settings;
    private final EdgeRunEvents runs;
    private final InstantFactory clock;
    private final Sinks.Many<Boolean> wakes = Sinks.many().multicast().directBestEffort();
    private final AtomicBoolean brokerDownLogged = new AtomicBoolean();
    private volatile Disposable loop;
    private volatile Instant lastPurge = Instant.EPOCH;

    public EdgePublisher(EdgeStore store, EdgeKeys keys, EdgeTransport transport, EdgeSettings settings, EdgeRunEvents runs, InstantFactory clock) {
        this.store = store;
        this.keys = keys;
        this.transport = transport;
        this.settings = settings;
        this.runs = runs;
        this.clock = clock;
    }

    private volatile boolean autoStartup = true;

    /** {@code graal.edge.broker.auto-startup}: false, the publisher does not run by itself (tests, maintenance). */
    public void setAutoStartup(boolean autoStartup) {
        this.autoStartup = autoStartup;
    }

    @Override
    public boolean isAutoStartup() {
        return this.autoStartup;
    }

    @Override
    public boolean isRunning() {
        return this.loop != null;
    }

    @Override
    public synchronized void start() {
        if (this.loop != null) {
            return;
        }
        if (!this.keys.active()) {
            log.error("Edge: command publisher NOT started — {}", this.keys.refusal().orElse("?"));
            return;
        }
        this.loop = Flux.merge(Flux.interval(this.settings.publishInterval()).map(t -> Boolean.TRUE), this.wakes.asFlux())
                .onBackpressureDrop()
                .concatMap(t -> tick().onErrorResume(e -> {
                    log.warn("Edge: publisher round failed ({})", e.toString());
                    return Mono.empty();
                }), 1)
                .subscribeOn(Schedulers.boundedElastic())
                .subscribe();
        log.info("Edge: command publisher started (polls every {})", this.settings.publishInterval());
    }

    @Override
    public synchronized void stop() {
        if (this.loop != null) {
            this.loop.dispose();
            this.loop = null;
        }
    }

    /** A command has just been stored by this replica: we do not wait for the next round. */
    public void wake() {
        this.wakes.tryEmitNext(Boolean.TRUE);
    }

    Mono<Void> tick() {
        Instant now = this.clock.now();
        Mono<Void> purge = Mono.empty();
        if (Duration.between(this.lastPurge, now).compareTo(Duration.ofMinutes(10)) > 0) {
            this.lastPurge = now;
            Instant before = now.minus(this.settings.retention());
            purge = this.store.purge(before, before, before, now)
                    .doOnNext(n -> {
                        if (n > 0) {
                            log.debug("Edge: cleanup, {} rows", n);
                        }
                    })
                    .then();
        }
        return expireOnce().then(publishOnce()).then(purge);
    }

    /** Publishes a batch; returns the number of commands published. */
    public Mono<Integer> publishOnce() {
        if (!this.keys.active()) {
            return Mono.just(0);
        }
        Instant now = this.clock.now();
        return this.store.claim(now, LEASE, BATCH)
                .flatMap(batch -> Flux.fromIterable(batch)
                        .concatMap(this::publish)
                        .reduce(0, Integer::sum));
    }

    private Mono<Integer> publish(EdgeStore.Outgoing message) {
        return payload(message)
                .flatMap(payload -> {
                    byte[] envelope = EdgeEnvelope.sign(this.keys, payload).toJson();
                    Instant now = this.clock.now();
                    Long expiration = message.notAfter() == null ? null : Math.max(1L, message.notAfter().toEpochMilli() - now.toEpochMilli());
                    return Mono.fromCallable(() -> {
                                this.transport.publish(EdgeSettings.commandRoutingKey(message.tenantId(), message.deviceId()), message.id(), envelope, expiration);
                                return Boolean.TRUE;
                            })
                            .subscribeOn(Schedulers.boundedElastic())
                            .flatMap(ok -> {
                                if (this.brokerDownLogged.compareAndSet(true, false)) {
                                    log.info("Edge: broker reachable again, publishing resumed");
                                }
                                return this.store.markSent(message.id(), this.clock.now()).thenReturn(1);
                            })
                            .onErrorResume(e -> {
                                if (this.brokerDownLogged.compareAndSet(false, true)) {
                                    log.warn("Edge: publication impossible ({}) — the commands stay queued and will be sent again", e.toString());
                                }
                                Instant later = this.clock.now();
                                long seconds = Math.min(MAX_BACKOFF.toSeconds(), 1L << Math.min(6, Math.max(0, message.attempts())));
                                return this.store.retryLater(message.id(), later.plusSeconds(seconds), later).thenReturn(0);
                            });
                })
                .switchIfEmpty(Mono.defer(() -> this.store.abandon(message.id(), "DEVICE_NOT_FOUND", this.clock.now()).thenReturn(0)));
    }

    /** The bytes of the message; a {@code desired} is (re)built at publication: always the CURRENT state. */
    Mono<byte[]> payload(EdgeStore.Outgoing message) {
        if (!EdgeMessages.DESIRED.equals(message.kind())) {
            return message.payload() == null ? Mono.empty() : Mono.just(message.payload().getBytes(StandardCharsets.UTF_8));
        }
        return this.store.desired(message.tenantId(), message.deviceId())
                .map(desired -> {
                    List<Map<String, Object>> services = new ArrayList<>();
                    for (EdgeStore.Service service : desired.services()) {
                        JsonNode node = EdgeJson.read(service.spec());
                        if (node != null && node.isObject()) {
                            @SuppressWarnings("unchecked")
                            Map<String, Object> map = EdgeJson.MAPPER.convertValue(node, LinkedHashMap.class);
                            map.put("run_id", service.runId());
                            services.add(map);
                        }
                    }
                    return EdgeMessages.desired(message.id(), message.tenantId(), message.deviceId(), this.clock.now(), desired.generation(), services);
                });
    }

    /** Closes the expired run commands without acknowledgement; returns their number. */
    public Mono<Integer> expireOnce() {
        Instant now = this.clock.now();
        return this.store.expireUnacknowledged(now.minus(this.settings.expiryGrace()), now, 100)
                .concatMap(expired -> this.store.run(expired.tenantId(), expired.runId())
                        .flatMap(run -> this.runs.fail(expired.tenantId(), expired.deviceId(), run, EdgeRunEvents.RUN_EXPIRED, null, now))
                        .doOnSubscribe(s -> log.warn("Edge: run {} not taken on by device {} before its deadline: RUN_EXPIRED",
                                expired.runId(), expired.deviceId()))
                        .onErrorResume(e -> {
                            log.error("Edge: RUN_EXPIRED failure of run {} not written", expired.runId(), e);
                            return Mono.empty();
                        })
                        .thenReturn(1))
                .reduce(0, Integer::sum);
    }

    static String newId() {
        return UUID.randomUUID().toString();
    }
}
