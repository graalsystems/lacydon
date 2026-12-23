package graal.systems.system.edge;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

/**
 * The publication of a signed command on the broker ({@code amq.topic}, key {@code graal.v1.<t>.<d>.cmd}).
 * BLOCKING (broker confirmation awaited): called off the event loop.
 */
public interface EdgeTransport {

    /**
     * @param expirationMs the lifetime of the message in the broker (AMQP property {@code expiration},
     *                     translated into MQTT 5 <em>message expiry interval</em>), {@code null} without a deadline
     * @throws RuntimeException broker absent, refusal or missing confirmation: the publisher will retry
     */
    void publish(String routingKey, String messageId, byte[] body, Long expirationMs);
}
