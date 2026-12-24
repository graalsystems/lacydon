package graal.systems.system.edge;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.rabbitmq.client.Channel;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.listener.api.ChannelAwareMessageListener;

import java.io.IOException;
import java.time.Duration;

/**
 * The listener of {@code graal.edge.events}, with MANUAL acknowledgement (security review, 2026-10-19).
 *
 * <ul>
 *   <li>processed, duplicate, or IGNORED (signature, shape, poisoned message): {@code basic.ack} — never
 *     replayed;</li>
 *   <li>transient error (database unavailable, timeout): {@code basic.reject(requeue=true)}.</li>
 * </ul>
 *
 * <p>Why not Spring AMQP's automatic mode: it returns a failed message with
 * {@code basic.nack(requeue=true)}, and RabbitMQ 4 does NOT count this nack in {@code x-delivery-limit}
 * (measured by the E3 chart lot on rabbitmq:4.3.6: 40 deliveries out of 40, no {@code x-delivery-count}).
 * Only {@code basic.reject(requeue=true)} and a close without ack are: the limit and the dead-letter
 * ({@code graal.edge.events.dlq}) only take effect that way.</p>
 */
@Slf4j
public class EdgeEventsListener implements ChannelAwareMessageListener {

    private final EdgeEventConsumer consumer;
    private final Duration timeout;
    private final Duration pause;

    public EdgeEventsListener(EdgeEventConsumer consumer, Duration timeout, Duration pause) {
        this.consumer = consumer;
        this.timeout = timeout;
        this.pause = pause;
    }

    @Override
    public void onMessage(Message message, Channel channel) throws IOException {
        long tag = message.getMessageProperties().getDeliveryTag();
        String routingKey = message.getMessageProperties().getReceivedRoutingKey();
        EdgeEventConsumer.Outcome outcome;
        try {
            // AMQP consumer thread, never an event loop: waiting here is allowed.
            outcome = this.consumer.handle(routingKey, message.getBody()).block(this.timeout);
        } catch (RuntimeException e) {
            // Transient: returned to the broker by REJECT (counted in x-delivery-limit); a pause avoids the hot loop.
            log.warn("Edge: event {} not processed ({}) — returned to the broker (reject, requeue)", routingKey, e.toString());
            sleep();
            channel.basicReject(tag, true);
            return;
        }
        if (outcome == EdgeEventConsumer.Outcome.IGNORED) {
            log.debug("Edge: event {} ignored, acknowledged", routingKey);
        }
        channel.basicAck(tag, false);
    }

    private void sleep() {
        if (this.pause.isZero()) {
            return;
        }
        try {
            Thread.sleep(this.pause.toMillis());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }
}
