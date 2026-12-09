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
 * L'écouteur de {@code graal.edge.events}, en acquittement MANUEL (revue sécurité, 2026-10-19).
 *
 * <ul>
 *   <li>traité, doublon, ou IGNORÉ (signature, forme, message empoisonné) : {@code basic.ack} — jamais rejoué ;</li>
 *   <li>erreur transitoire (base indisponible, délai) : {@code basic.reject(requeue=true)}.</li>
 * </ul>
 *
 * <p>Pourquoi pas le mode automatique de Spring AMQP : il rend un message en échec par
 * {@code basic.nack(requeue=true)}, et RabbitMQ 4 ne compte PAS ce nack dans {@code x-delivery-limit}
 * (mesuré par le lot chart E3 sur rabbitmq:4.3.6 : 40 livraisons sur 40, aucun {@code x-delivery-count}).
 * Seuls {@code basic.reject(requeue=true)} et une fermeture sans ack le sont : la limite et la dead-letter
 * ({@code graal.edge.events.dlq}) ne prennent effet qu'ainsi.</p>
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
            // Fil du consommateur AMQP, jamais une boucle d'événements : attendre ici est permis.
            outcome = this.consumer.handle(routingKey, message.getBody()).block(this.timeout);
        } catch (RuntimeException e) {
            // Transitoire : rendu au broker par REJECT (compté dans x-delivery-limit) ; une pause évite la boucle chaude.
            log.warn("Edge : événement {} non traité ({}) — rendu au broker (reject, requeue)", routingKey, e.toString());
            sleep();
            channel.basicReject(tag, true);
            return;
        }
        if (outcome == EdgeEventConsumer.Outcome.IGNORED) {
            log.debug("Edge : événement {} ignoré, acquitté", routingKey);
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
