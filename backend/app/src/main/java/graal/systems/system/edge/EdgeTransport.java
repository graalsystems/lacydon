package graal.systems.system.edge;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

/**
 * La publication d'une commande signée sur le broker ({@code amq.topic}, clé {@code graal.v1.<t>.<d>.cmd}).
 * BLOQUANTE (confirmation du broker attendue) : appelée hors boucle d'événements.
 */
public interface EdgeTransport {

    /**
     * @param expirationMs la durée de vie du message dans le broker (propriété AMQP {@code expiration},
     *                     traduite en <em>message expiry interval</em> MQTT 5), {@code null} sans échéance
     * @throws RuntimeException broker absent, refus ou confirmation manquante : l'éditeur reprendra
     */
    void publish(String routingKey, String messageId, byte[] body, Long expirationMs);
}
