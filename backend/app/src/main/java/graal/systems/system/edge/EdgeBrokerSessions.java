package graal.systems.system.edge;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import reactor.core.publisher.Mono;

/**
 * Cuts a device's MQTT connection to the broker (debt 61) by DELETING its session queues
 * ({@code mqtt-subscription-graal-<d>qos1}, {@code qos0}, {@code mqtt-will-graal-<d>}). Measured on
 * RabbitMQ 4.3.6 (2026-10-23): the Web MQTT connection drops in 0.01 s, with an AMQP account without tags
 * ({@code configure} permission on these names only); the commands pending in the session go
 * with it. The hook's refusal is not enough: the MQTT plugin does not ask again for a topic permission already
 * granted on the connection.
 */
public interface EdgeBrokerSessions {

    /** The MQTT session queues of a device (names of the RabbitMQ MQTT plugin, client {@code graal-<d>}). */
    static java.util.List<String> sessionQueues(String deviceId) {
        String client = "graal-" + deviceId;
        return java.util.List.of("mqtt-subscription-" + client + "qos1", "mqtt-subscription-" + client + "qos0", "mqtt-will-" + client);
    }

    Mono<Void> close(String deviceId);
}
