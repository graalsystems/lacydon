package graal.systems.system.edge;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;

import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import java.util.List;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Security review (2026-10-19): the event queue is BOUNDED (deliveries, dead-letter) and the
 * TLS connection to the broker verifies the host name. Without a broker: the configuration alone.
 */
class EdgeAmqpConfigurationTest {

    @Test
    @DisplayName("graal.edge.events: quorum, x-delivery-limit, dead-letter through graal.edge.events.dlx to graal.edge.events.dlq (quorum too)")
    void theEventsQueueIsBounded() {
        EdgeAmqpConfiguration configuration = new EdgeAmqpConfiguration();
        Queue queue = configuration.edgeEventsQueue(7);
        assertThat(queue.getName()).isEqualTo("graal.edge.events");
        assertThat(queue.isDurable()).isTrue();
        assertThat(queue.getArguments())
                .containsEntry("x-queue-type", "quorum")
                .containsEntry("x-delivery-limit", 7)
                .containsEntry("x-dead-letter-exchange", "graal.edge.events.dlx")
                .containsEntry("x-dead-letter-routing-key", "graal.edge.events.dlq");
        Queue dlq = configuration.edgeEventsDeadLetterQueue();
        assertThat(dlq.getName()).isEqualTo(EdgeAmqpConfiguration.EVENTS_DLQ);
        assertThat(dlq.getArguments()).containsEntry("x-queue-type", "quorum");
        assertThat(configuration.edgeEventsQueue(0).getArguments()).as("minimum bound").containsEntry("x-delivery-limit", 1);
        Binding binding = configuration.edgeEventsDeadLetterBinding();
        assertThat(binding.getExchange()).isEqualTo(EdgeAmqpConfiguration.EVENTS_DLX);
        assertThat(binding.getDestination()).isEqualTo(EdgeAmqpConfiguration.EVENTS_DLQ);
    }

    /**
     * A copy of the permissions that {@code deploy/graal/templates/edge-configmap.yaml} grants graal-api:
     * everything graal-api declares, binds or designates as dead-letter must fall within them. On 2026-10-19, an
     * {@code x-dead-letter-exchange=""} required write on {@code amq.default}: queue never declared.
     * Changing one without the other fails this test.
     */
    private static final Pattern CONFIGURE = Pattern.compile("^(graal\\.edge\\..*|mqtt-subscription-graal-[A-Za-z0-9_-]+qos[01]|mqtt-will-graal-[A-Za-z0-9_-]+)$");
    private static final Pattern WRITE_READ = Pattern.compile("^(amq\\.topic|graal\\.edge\\..*)$");

    @Test
    @DisplayName("Everything that graal-api declares falls under the AMQP permissions granted by the chart")
    void everythingDeclaredFitsTheChartPermissions() {
        EdgeAmqpConfiguration configuration = new EdgeAmqpConfiguration();
        Queue queue = configuration.edgeEventsQueue(10);
        for (String name : List.of(queue.getName(), configuration.edgeEventsDeadLetterQueue().getName(),
                configuration.edgeEventsDeadLetterExchange().getName())) {
            assertThat(CONFIGURE.matcher(name).matches()).as("configure %s", name).isTrue();
            assertThat(WRITE_READ.matcher(name).matches()).as("write/read %s", name).isTrue();
        }
        // Debt 61: deleting a device's MQTT session queues (which cuts its connection) requires configure.
        for (String session : EdgeBrokerSessions.sessionQueues("1f7999f7-a211-4f9e-bb50-45d6739a45f3")) {
            assertThat(CONFIGURE.matcher(session).matches()).as("configure %s", session).isTrue();
        }
        assertThat(CONFIGURE.matcher("mqtt-subscription-other-chose").matches()).as("nothing else").isFalse();
        String dlx = (String) queue.getArguments().get("x-dead-letter-exchange");
        assertThat(WRITE_READ.matcher(dlx).matches()).as("write on the dead-letter exchange '%s'", dlx).isTrue();
        for (Binding binding : List.of(configuration.edgeEventsBinding(), configuration.edgeEventsDeadLetterBinding())) {
            assertThat(WRITE_READ.matcher(binding.getExchange()).matches()).as("read de %s", binding.getExchange()).isTrue();
            assertThat(WRITE_READ.matcher(binding.getDestination()).matches()).as("write on %s", binding.getDestination()).isTrue();
        }
    }

    @Test
    @DisplayName("ssl=true: the TLS socket verifies the hostname (endpointIdentificationAlgorithm HTTPS)")
    void tlsVerifiesTheHostname() throws Exception {
        CachingConnectionFactory factory = new EdgeAmqpConfiguration().edgeConnectionFactory("broker.graal.test", 5671, "/", "graal-api", "x", true);
        try {
            assertThat(factory.getRabbitConnectionFactory().isSSL()).isTrue();
            SSLSocket socket = Mockito.mock(SSLSocket.class);
            Mockito.when(socket.getSSLParameters()).thenReturn(new SSLParameters());
            factory.getRabbitConnectionFactory().getSocketConfigurator().configure(socket);
            ArgumentCaptor<SSLParameters> parameters = ArgumentCaptor.forClass(SSLParameters.class);
            // amqp-client 5.37 verifies the hostname by itself in useSslProtocol: the parameters are then set twice.
            Mockito.verify(socket, Mockito.atLeastOnce()).setSSLParameters(parameters.capture());
            assertThat(parameters.getAllValues()).extracting(SSLParameters::getEndpointIdentificationAlgorithm).containsOnly("HTTPS");
        } finally {
            factory.destroy();
        }
    }
}
