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
 * Revue sécurité (2026-10-19) : la file des événements est BORNÉE (livraisons, dead-letter) et la
 * connexion TLS au broker vérifie le nom d'hôte. Sans broker : la configuration seule.
 */
class EdgeAmqpConfigurationTest {

    @Test
    @DisplayName("graal.edge.events : quorum, x-delivery-limit, dead-letter par graal.edge.events.dlx vers graal.edge.events.dlq (quorum aussi)")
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
        assertThat(configuration.edgeEventsQueue(0).getArguments()).as("borne minimale").containsEntry("x-delivery-limit", 1);
        Binding binding = configuration.edgeEventsDeadLetterBinding();
        assertThat(binding.getExchange()).isEqualTo(EdgeAmqpConfiguration.EVENTS_DLX);
        assertThat(binding.getDestination()).isEqualTo(EdgeAmqpConfiguration.EVENTS_DLQ);
    }

    /**
     * Copie des droits que {@code deploy/graal/templates/edge-configmap.yaml} accorde à graal-api : tout
     * ce que graal-api déclare, lie ou désigne en dead-letter doit y tomber. Le 2026-10-19, un
     * {@code x-dead-letter-exchange=""} exigeait l'écriture sur {@code amq.default} : file jamais déclarée.
     * Changer l'un sans l'autre fait échouer ce test.
     */
    private static final Pattern CONFIGURE = Pattern.compile("^(graal\\.edge\\..*|mqtt-subscription-graal-[A-Za-z0-9_-]+qos[01]|mqtt-will-graal-[A-Za-z0-9_-]+)$");
    private static final Pattern WRITE_READ = Pattern.compile("^(amq\\.topic|graal\\.edge\\..*)$");

    @Test
    @DisplayName("Tout ce que graal-api déclare tombe sous les droits AMQP accordés par le chart")
    void everythingDeclaredFitsTheChartPermissions() {
        EdgeAmqpConfiguration configuration = new EdgeAmqpConfiguration();
        Queue queue = configuration.edgeEventsQueue(10);
        for (String name : List.of(queue.getName(), configuration.edgeEventsDeadLetterQueue().getName(),
                configuration.edgeEventsDeadLetterExchange().getName())) {
            assertThat(CONFIGURE.matcher(name).matches()).as("configure %s", name).isTrue();
            assertThat(WRITE_READ.matcher(name).matches()).as("write/read %s", name).isTrue();
        }
        // Dette 61 : supprimer les files de session MQTT d'un device (ce qui coupe sa connexion) exige configure.
        for (String session : EdgeBrokerSessions.sessionQueues("1f7999f7-a211-4f9e-bb50-45d6739a45f3")) {
            assertThat(CONFIGURE.matcher(session).matches()).as("configure %s", session).isTrue();
        }
        assertThat(CONFIGURE.matcher("mqtt-subscription-autre-chose").matches()).as("rien d'autre").isFalse();
        String dlx = (String) queue.getArguments().get("x-dead-letter-exchange");
        assertThat(WRITE_READ.matcher(dlx).matches()).as("écriture sur l'échange de dead-letter « %s »", dlx).isTrue();
        for (Binding binding : List.of(configuration.edgeEventsBinding(), configuration.edgeEventsDeadLetterBinding())) {
            assertThat(WRITE_READ.matcher(binding.getExchange()).matches()).as("lecture de %s", binding.getExchange()).isTrue();
            assertThat(WRITE_READ.matcher(binding.getDestination()).matches()).as("écriture sur %s", binding.getDestination()).isTrue();
        }
    }

    @Test
    @DisplayName("ssl=true : la socket TLS vérifie le nom d'hôte (endpointIdentificationAlgorithm HTTPS)")
    void tlsVerifiesTheHostname() throws Exception {
        CachingConnectionFactory factory = new EdgeAmqpConfiguration().edgeConnectionFactory("broker.graal.test", 5671, "/", "graal-api", "x", true);
        try {
            assertThat(factory.getRabbitConnectionFactory().isSSL()).isTrue();
            SSLSocket socket = Mockito.mock(SSLSocket.class);
            Mockito.when(socket.getSSLParameters()).thenReturn(new SSLParameters());
            factory.getRabbitConnectionFactory().getSocketConfigurator().configure(socket);
            ArgumentCaptor<SSLParameters> parameters = ArgumentCaptor.forClass(SSLParameters.class);
            Mockito.verify(socket).setSSLParameters(parameters.capture());
            assertThat(parameters.getValue().getEndpointIdentificationAlgorithm()).isEqualTo("HTTPS");
        } finally {
            factory.destroy();
        }
    }
}
