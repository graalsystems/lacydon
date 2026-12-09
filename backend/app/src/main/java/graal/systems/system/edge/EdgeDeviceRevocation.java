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
 * {@link EdgeDeviceRevocationAdapter} (dette 61). D'ABORD la connexion au broker, indépendamment de la base
 * (c'est l'étape de sécurité) ; puis la boîte d'envoi, l'état désiré et les runs ouverts. La coupure est
 * REJOUÉE après la durée du cache d'authentification du broker ({@code auth_cache.cache_ttl}) + 2 s : un
 * device hostile qui se reconnecte dans cette fenêtre retrouve une décision {@code allow} en cache ; passé
 * ce délai, le hook est rappelé et refuse (device inconnu).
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
            log.warn("Edge : pas de broker dans ce processus — la connexion du device révoqué {} n'est pas coupée", deviceId);
            return Mono.empty();
        }
        return Mono.defer(() -> sessions.close(deviceId))
                .retryWhen(Retry.backoff(3, Duration.ofSeconds(1)))
                .onErrorResume(e -> {
                    log.warn("Edge : connexion au broker du device révoqué {} non coupée : {}", deviceId, e.toString());
                    return Mono.empty();
                });
    }

    private Mono<Void> platform(Tenant tenant, Device device) {
        Instant now = this.clock.now();
        return this.store.revokeDevice(tenant.getId(), device.getId(), now)
                .flatMap(revoked -> {
                    log.info("Edge : device {} révoqué — {} commande(s) retirée(s), {} service(s) retiré(s), {} run(s) ouvert(s) en échec",
                            device.getId(), revoked.messages(), revoked.services(), revoked.openRuns().size());
                    return Flux.fromIterable(revoked.openRuns())
                            .concatMap(run -> this.runs.fail(tenant.getId(), device.getId(), run, EdgeRunEvents.DEVICE_REVOKED, null, now)
                                    .onErrorResume(e -> {
                                        log.warn("Edge : run {} du device révoqué {} non clos : {}", run.runId(), device.getId(), e.toString());
                                        return Mono.empty();
                                    }))
                            .then();
                })
                .onErrorResume(e -> {
                    log.warn("Edge : boîte d'envoi du device révoqué {} non vidée : {}", device.getId(), e.toString());
                    return Mono.empty();
                });
    }
}
