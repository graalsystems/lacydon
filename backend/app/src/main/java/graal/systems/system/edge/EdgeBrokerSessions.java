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
 * Coupe la connexion MQTT d'un device au broker (dette 61) en SUPPRIMANT ses files de session
 * ({@code mqtt-subscription-graal-<d>qos1}, {@code qos0}, {@code mqtt-will-graal-<d>}). Mesuré sur
 * RabbitMQ 4.3.6 (2026-10-23) : la connexion Web MQTT tombe en 0,01 s, avec un compte AMQP sans tag
 * (droit {@code configure} sur ces noms seulement) ; les commandes en attente dans la session partent
 * avec elle. Le refus du hook ne suffit pas : le plugin MQTT ne redemande pas un droit de sujet déjà
 * accordé sur la connexion.
 */
public interface EdgeBrokerSessions {

    /** Les files de session MQTT d'un device (noms du plugin RabbitMQ MQTT, client {@code graal-<d>}). */
    static java.util.List<String> sessionQueues(String deviceId) {
        String client = "graal-" + deviceId;
        return java.util.List.of("mqtt-subscription-" + client + "qos1", "mqtt-subscription-" + client + "qos0", "mqtt-will-" + client);
    }

    Mono<Void> close(String deviceId);
}
