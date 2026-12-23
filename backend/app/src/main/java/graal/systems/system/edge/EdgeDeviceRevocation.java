package graal.systems.system.edge;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.core.date.InstantFactory;
import graal.systems.system.Device;
import graal.systems.system.adapter.EdgeDeviceRevocationAdapter;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.util.retry.Retry;

import java.time.Duration;
import java.time.Instant;
import java.util.function.Supplier;

/**
 * {@link EdgeDeviceRevocationAdapter} (debt 61). FIRST the connection to the broker, independently of the
 * database
 * (this is the security step); then the outbox, the desired state and the open runs. The cut is
 * REPLAYED after the duration of the broker's authentication cache ({@code auth_cache.cache_ttl}) + 2 s: a
 * hostile device that reconnects within this window finds an {@code allow} decision still cached; past
 * that delay, the hook is called again and refuses (unknown device).
 */
@Slf4j
public class EdgeDeviceRevocation implements EdgeDeviceRevocationAdapter {

    private final EdgeStore store;
    private final EdgeRunEvents runs;
    private final InstantFactory clock;
    private final Supplier<EdgeBrokerSessions> broker;
    private final Duration recloseAfter;

    public EdgeDeviceRevocation(EdgeStore store, EdgeRunEvents runs, InstantFactory clock, Supplier<EdgeBrokerSessions> broker,
                                Duration recloseAfter) {
        this.store = store;
        this.runs = runs;
        this.clock = clock;
        this.broker = broker;
        this.recloseAfter = recloseAfter;
    }

    @Override
    public Mono<Void> revoke(Tenant tenant, Device device) {
        Mono<Void> connection = close(device.getId())
                .doOnSuccess(v -> close(device.getId()).delaySubscription(this.recloseAfter).subscribe());
        return Mono.when(connection, platform(tenant, device));
    }

    private Mono<Void> close(String deviceId) {
        EdgeBrokerSessions sessions = this.broker.get();
        if (sessions == null) {
            log.warn("Edge: no broker in this process — the connection of revoked device {} is not cut", deviceId);
            return Mono.empty();
        }
        return Mono.defer(() -> sessions.close(deviceId))
                .retryWhen(Retry.backoff(3, Duration.ofSeconds(1)))
                .onErrorResume(e -> {
                    log.warn("Edge: broker connection of revoked device {} not cut: {}", deviceId, e.toString());
                    return Mono.empty();
                });
    }

    private Mono<Void> platform(Tenant tenant, Device device) {
        Instant now = this.clock.now();
        return this.store.revokeDevice(tenant.getId(), device.getId(), now)
                .flatMap(revoked -> {
                    log.info("Edge: device {} revoked — {} command(s) removed, {} service(s) removed, {} open run(s) failed",
                            device.getId(), revoked.messages(), revoked.services(), revoked.openRuns().size());
                    return Flux.fromIterable(revoked.openRuns())
                            .concatMap(run -> this.runs.fail(tenant.getId(), device.getId(), run, EdgeRunEvents.DEVICE_REVOKED, null, now)
                                    .onErrorResume(e -> {
                                        log.warn("Edge: run {} of revoked device {} not closed: {}", run.runId(), device.getId(), e.toString());
                                        return Mono.empty();
                                    }))
                            .then();
                })
                .onErrorResume(e -> {
                    log.warn("Edge: outbox of revoked device {} not emptied: {}", device.getId(), e.toString());
                    return Mono.empty();
                });
    }
}
