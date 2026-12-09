package graal.systems.system.edge;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.core.AmqpAdmin;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/** {@link EdgeBrokerSessions} par l'AMQP de graal-api ({@code queue.delete}, idempotent : une file absente n'est pas une erreur). */
@Slf4j
public class RabbitEdgeBrokerSessions implements EdgeBrokerSessions {

    private final AmqpAdmin admin;

    public RabbitEdgeBrokerSessions(AmqpAdmin admin) {
        this.admin = admin;
    }

    @Override
    public Mono<Void> close(String deviceId) {
        return Flux.fromIterable(EdgeBrokerSessions.sessionQueues(deviceId))
                .concatMap(queue -> Mono.fromCallable(() -> this.admin.deleteQueue(queue)).subscribeOn(Schedulers.boundedElastic()))
                .then()
                .doOnSuccess(v -> log.info("Edge : files de session MQTT du device {} supprimées — sa connexion au broker est coupée", deviceId));
    }
}
