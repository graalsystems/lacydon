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
 * L'éditeur de la boîte d'envoi (ADR 0085) : prend les commandes en attente ({@link EdgeStore#claim},
 * {@code FOR UPDATE SKIP LOCKED} + bail : UNE publication même à deux répliques), les SIGNE par la clé de
 * la plateforme du moment, les publie sur {@code amq.topic} et les marque {@code sent}. Broker absent :
 * la commande reste en file et repart plus tard (reprise exponentielle, plafonnée à une minute).
 *
 * <p>Le même tour clôt les commandes {@code run} restées sans acquittement au-delà de {@code not_after}
 * (+ marge) : le run passe {@code failed}, raison {@code RUN_EXPIRED}.</p>
 *
 * <p>Réveil : immédiat dans la réplique qui vient de ranger une commande ({@link #wake()}), sinon toutes
 * les {@code graal.edge.publisher.interval} (2 s) dans chaque réplique.</p>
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

    /** {@code graal.edge.broker.auto-startup} : faux, l'éditeur ne tourne pas tout seul (tests, maintenance). */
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
            log.error("Edge : éditeur des commandes NON démarré — {}", this.keys.refusal().orElse("?"));
            return;
        }
        this.loop = Flux.merge(Flux.interval(this.settings.publishInterval()).map(t -> Boolean.TRUE), this.wakes.asFlux())
                .onBackpressureDrop()
                .concatMap(t -> tick().onErrorResume(e -> {
                    log.warn("Edge : tour de l'éditeur en échec ({})", e.toString());
                    return Mono.empty();
                }), 1)
                .subscribeOn(Schedulers.boundedElastic())
                .subscribe();
        log.info("Edge : éditeur des commandes démarré (relève toutes les {})", this.settings.publishInterval());
    }

    @Override
    public synchronized void stop() {
        if (this.loop != null) {
            this.loop.dispose();
            this.loop = null;
        }
    }

    /** Une commande vient d'être rangée par cette réplique : on n'attend pas la relève. */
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
                            log.debug("Edge : ménage, {} lignes", n);
                        }
                    })
                    .then();
        }
        return expireOnce().then(publishOnce()).then(purge);
    }

    /** Publie un lot ; rend le nombre de commandes publiées. */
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
                                    log.info("Edge : broker de nouveau joignable, publication reprise");
                                }
                                return this.store.markSent(message.id(), this.clock.now()).thenReturn(1);
                            })
                            .onErrorResume(e -> {
                                if (this.brokerDownLogged.compareAndSet(false, true)) {
                                    log.warn("Edge : publication impossible ({}) — les commandes restent en file et repartiront", e.toString());
                                }
                                Instant later = this.clock.now();
                                long seconds = Math.min(MAX_BACKOFF.toSeconds(), 1L << Math.min(6, Math.max(0, message.attempts())));
                                return this.store.retryLater(message.id(), later.plusSeconds(seconds), later).thenReturn(0);
                            });
                })
                .switchIfEmpty(Mono.defer(() -> this.store.abandon(message.id(), "DEVICE_NOT_FOUND", this.clock.now()).thenReturn(0)));
    }

    /** Les octets du message ; un {@code desired} est (re)construit à la publication : toujours l'état COURANT. */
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

    /** Clôt les commandes run échues sans acquittement ; rend leur nombre. */
    public Mono<Integer> expireOnce() {
        Instant now = this.clock.now();
        return this.store.expireUnacknowledged(now.minus(this.settings.expiryGrace()), now, 100)
                .concatMap(expired -> this.store.run(expired.tenantId(), expired.runId())
                        .flatMap(run -> this.runs.fail(expired.tenantId(), expired.deviceId(), run, EdgeRunEvents.RUN_EXPIRED, null, now))
                        .doOnSubscribe(s -> log.warn("Edge : run {} non pris en charge par le device {} avant son échéance : RUN_EXPIRED",
                                expired.runId(), expired.deviceId()))
                        .onErrorResume(e -> {
                            log.error("Edge : échec RUN_EXPIRED du run {} non écrit", expired.runId(), e);
                            return Mono.empty();
                        })
                        .thenReturn(1))
                .reduce(0, Integer::sum);
    }

    static String newId() {
        return UUID.randomUUID().toString();
    }
}
