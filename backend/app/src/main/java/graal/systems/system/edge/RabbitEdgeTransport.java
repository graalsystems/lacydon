package graal.systems.system.edge;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.core.RabbitTemplate;

/**
 * {@link EdgeTransport} through AMQP 0.9.1 to {@code amq.topic} (RabbitMQ, MQTT plugin): persistent message,
 * confirmed by the broker before being counted as published.
 */
public class RabbitEdgeTransport implements EdgeTransport {

    private final RabbitTemplate template;
    private final long confirmTimeoutMs;

    public RabbitEdgeTransport(RabbitTemplate template, long confirmTimeoutMs) {
        this.template = template;
        this.confirmTimeoutMs = confirmTimeoutMs;
    }

    @Override
    public void publish(String routingKey, String messageId, byte[] body, Long expirationMs) {
        MessageProperties properties = new MessageProperties();
        properties.setContentType(MessageProperties.CONTENT_TYPE_JSON);
        properties.setDeliveryMode(MessageDeliveryMode.PERSISTENT);
        properties.setMessageId(messageId);
        if (expirationMs != null) {
            properties.setExpiration(String.valueOf(Math.max(1L, expirationMs)));
        }
        Message message = new Message(body, properties);
        this.template.invoke(operations -> {
            operations.send(EdgeSettings.EXCHANGE, routingKey, message);
            operations.waitForConfirmsOrDie(this.confirmTimeoutMs);
            return Boolean.TRUE;
        });
    }
}
