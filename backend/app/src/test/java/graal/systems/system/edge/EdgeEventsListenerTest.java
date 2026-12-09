package graal.systems.system.edge;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.rabbitmq.client.Channel;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import org.springframework.amqp.core.AcknowledgeMode;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.amqp.rabbit.listener.SimpleMessageListenerContainer;
import reactor.core.publisher.Mono;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Revue sécurité + mesure du lot chart E3 (rabbitmq:4.3.6) : {@code x-delivery-limit} ne compte pas un
 * {@code basic.nack(requeue=true)}. Le consommateur acquitte donc À LA MAIN : ack sinon REJECT, jamais nack.
 */
class EdgeEventsListenerTest {

    private static Message message(long tag) {
        MessageProperties properties = new MessageProperties();
        properties.setDeliveryTag(tag);
        properties.setReceivedRoutingKey("graal.v1.t.d.evt");
        return new Message(new byte[]{'{', '}'}, properties);
    }

    private static EdgeEventsListener listener(Mono<EdgeEventConsumer.Outcome> outcome) {
        EdgeEventConsumer consumer = Mockito.mock(EdgeEventConsumer.class);
        Mockito.when(consumer.handle(ArgumentMatchers.anyString(), ArgumentMatchers.any())).thenReturn(outcome);
        return new EdgeEventsListener(consumer, Duration.ofSeconds(5), Duration.ZERO);
    }

    @Test
    @DisplayName("erreur transitoire (base indisponible) : basic.reject(requeue=true), JAMAIS basic.nack (non compté par x-delivery-limit)")
    void aTransientErrorIsRejectedNotNacked() throws Exception {
        Channel channel = Mockito.mock(Channel.class);
        listener(Mono.error(new IllegalStateException("base indisponible"))).onMessage(message(42), channel);
        Mockito.verify(channel).basicReject(42L, true);
        Mockito.verify(channel, Mockito.never()).basicNack(ArgumentMatchers.anyLong(), ArgumentMatchers.anyBoolean(), ArgumentMatchers.anyBoolean());
        Mockito.verify(channel, Mockito.never()).basicAck(ArgumentMatchers.anyLong(), ArgumentMatchers.anyBoolean());
    }

    @Test
    @DisplayName("traité, doublon, IGNORÉ (empoisonné compris) : basic.ack, ni reject ni nack")
    void everythingElseIsAcked() throws Exception {
        for (EdgeEventConsumer.Outcome outcome : EdgeEventConsumer.Outcome.values()) {
            Channel channel = Mockito.mock(Channel.class);
            listener(Mono.just(outcome)).onMessage(message(7), channel);
            Mockito.verify(channel).basicAck(7L, false);
            Mockito.verify(channel, Mockito.never()).basicReject(ArgumentMatchers.anyLong(), ArgumentMatchers.anyBoolean());
            Mockito.verify(channel, Mockito.never()).basicNack(ArgumentMatchers.anyLong(), ArgumentMatchers.anyBoolean(), ArgumentMatchers.anyBoolean());
        }
    }

    @Test
    @DisplayName("le conteneur de graal.edge.events est en acquittement MANUEL, avec cet écouteur")
    void theContainerIsManual() {
        CachingConnectionFactory factory = new CachingConnectionFactory("localhost", 5672);
        try {
            SimpleMessageListenerContainer container = new EdgeAmqpConfiguration().edgeEventsListener(factory, Mockito.mock(EdgeEventConsumer.class), false, 1);
            assertThat(container.getAcknowledgeMode()).isEqualTo(AcknowledgeMode.MANUAL);
            assertThat(container.getMessageListener()).isInstanceOf(EdgeEventsListener.class);
        } finally {
            factory.destroy();
        }
    }
}
