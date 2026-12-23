package graal.systems.system.edge;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.app.modules.RuntimeCondition;
import graal.systems.core.date.InstantFactory;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.rabbit.listener.SimpleMessageListenerContainer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;

/**
 * What talks to the broker (ADR 0085: RabbitMQ 4, AMQP 0.9.1 to {@code amq.topic}), ONLY if
 * {@code graal.edge.enabled=true}. The account is a user INTERNAL to the broker
 * ({@code graal.edge.broker.username|password}, values in Infisical, never in the repository), never
 * delegated to the HTTP hook.
 *
 * <p>Broker absent: the application starts anyway. The connection is made on first use and
 * resumes by itself; the {@code graal.edge.events} queue (quorum) and its binding
 * {@code graal.v1.*.*.evt.#} are declared on each connection ({@link RabbitAdmin}); the consumer
 * retries (neither a missing queue nor an authentication refusal stops it); the publisher keeps commands
 * queued.</p>
 */
@Slf4j
@Configuration(proxyBeanMethods = false)
@RuntimeCondition(name = "graal.edge.enabled")
public class EdgeAmqpConfiguration {

    @Bean(destroyMethod = "destroy")
    public CachingConnectionFactory edgeConnectionFactory(@Value("${graal.edge.broker.host:localhost}") String host,
                                                          @Value("${graal.edge.broker.port:5672}") int port,
                                                          @Value("${graal.edge.broker.vhost:/}") String vhost,
                                                          @Value("${graal.edge.broker.username:graal-api}") String username,
                                                          @Value("${graal.edge.broker.password:}") String password,
                                                          @Value("${graal.edge.broker.ssl:false}") boolean ssl) {
        CachingConnectionFactory factory = new CachingConnectionFactory(host, port);
        factory.setVirtualHost(vhost);
        factory.setUsername(username);
        factory.setPassword(password);
        factory.setConnectionNameStrategy(cf -> "graal-api");
        factory.setPublisherConfirmType(CachingConnectionFactory.ConfirmType.SIMPLE);
        factory.getRabbitConnectionFactory().setConnectionTimeout(5_000);
        factory.getRabbitConnectionFactory().setAutomaticRecoveryEnabled(false);
        if (ssl) {
            try {
                factory.getRabbitConnectionFactory().useSslProtocol(javax.net.ssl.SSLContext.getDefault());
                factory.getRabbitConnectionFactory().enableHostnameVerification();
            } catch (java.security.GeneralSecurityException e) {
                throw new IllegalStateException("graal.edge.broker.ssl: TLS context unavailable", e);
            }
        }
        log.info("Edge: AMQP broker {}:{} vhost {} (user {}{})", host, port, vhost, username, ssl ? ", TLS" : "");
        return factory;
    }

    @Bean
    public RabbitTemplate edgeRabbitTemplate(CachingConnectionFactory edgeConnectionFactory) {
        RabbitTemplate template = new RabbitTemplate(edgeConnectionFactory);
        template.setMandatory(false);
        return template;
    }

    /** The queue of messages that could not be processed after {@code x-delivery-limit} deliveries. */
    public static final String EVENTS_DLQ = EdgeSettings.EVENTS_QUEUE + ".dlq";

    /**
     * The dead-letter exchange, DEDICATED: the default exchange ({@code ""}) required the permission to write on
     * {@code amq.default}, which the chart does not grant — the queue was never declared and no event
     * was consumed (e2e proof of 2026-10-19). This name falls under {@code graal.edge.*}, already granted.
     */
    public static final String EVENTS_DLX = EdgeSettings.EVENTS_QUEUE + ".dlx";

    /**
     * The quorum queue of events, BOUNDED (security review, 2026-10-19): beyond
     * {@code graal.edge.events.delivery-limit} deliveries (default 10), a message goes to dead-letter
     * ({@link #EVENTS_DLQ}, through the {@link #EVENTS_DLX} exchange) instead of being redelivered endlessly — a
     * poisoned message no longer blocks the consumers of all tenants.
     *
     * <p><strong>Redeclaration.</strong> The arguments of a quorum queue do not change after the fact: a
     * {@code graal.edge.events} queue declared WITHOUT them (bench E0, {@code plat.py setup}) makes the
     * declaration fail ({@code PRECONDITION_FAILED}, inequivalent arguments). Choice: the NAME stays (lot E1
     * is deployed neither on dev nor on prod, no queue exists there); the failure is reported as ERROR with the
     * remedy
     * ({@link #declarationRefused}), the existing queue is still consumed, and RabbitMQ 4 already bounds it to 20
     * deliveries by default (without dead-letter: the message is then discarded).</p>
     */
    @Bean
    public Queue edgeEventsQueue(@Value("${graal.edge.events.delivery-limit:10}") int deliveryLimit) {
        return eventsQueue(deliveryLimit);
    }

    static Queue eventsQueue(int deliveryLimit) {
        return QueueBuilder.durable(EdgeSettings.EVENTS_QUEUE).quorum()
                .deliveryLimit(Math.max(1, deliveryLimit))
                .deadLetterExchange(EVENTS_DLX)
                .deadLetterRoutingKey(EVENTS_DLQ)
                .build();
    }

    @Bean
    public Queue edgeEventsDeadLetterQueue() {
        return QueueBuilder.durable(EVENTS_DLQ).quorum().build();
    }

    @Bean
    public DirectExchange edgeEventsDeadLetterExchange() {
        return new DirectExchange(EVENTS_DLX, true, false);
    }

    @Bean
    public Binding edgeEventsDeadLetterBinding() {
        return new Binding(EVENTS_DLQ, Binding.DestinationType.QUEUE, EVENTS_DLX, EVENTS_DLQ, null);
    }

    /** A declaration refused by the broker: reported, with the remedy, instead of a buried WARN. */
    @org.springframework.context.event.EventListener
    public void declarationRefused(org.springframework.amqp.rabbit.core.DeclarationExceptionEvent event) {
        if (event.getDeclarable() instanceof Queue queue && queue.getName().startsWith(EdgeSettings.EVENTS_QUEUE)) {
            // Two possible causes, both stated: a permissions refusal (ACCESS_REFUSED) or a queue of the same
            // name already declared with other arguments (PRECONDITION_FAILED).
            log.error("Edge: queue {} could not be declared with its arguments ({}): {}. ACCESS_REFUSED → the permissions "
                            + "of graal-api's AMQP account (chart: configure/write/read on graal.edge.*); PRECONDITION_FAILED → "
                            + "a queue of the same name exists with other arguments: with a broker empty of pending messages, "
                            + "rabbitmqctl delete_queue {} then restart graal-api (or a policy dead-letter-exchange={} / "
                            + "dead-letter-routing-key={} / delivery-limit on that name).",
                    queue.getName(), queue.getArguments(), rootMessage(event.getThrowable()), queue.getName(), EVENTS_DLX, EVENTS_DLQ);
        }
    }

    private static String rootMessage(Throwable t) {
        Throwable root = t;
        while (root != null && root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        return root == null ? "unknown cause" : String.valueOf(root.getMessage());
    }

    @Bean
    public Binding edgeEventsBinding() {
        return new Binding(EdgeSettings.EVENTS_QUEUE, Binding.DestinationType.QUEUE, EdgeSettings.EXCHANGE, EdgeSettings.EVENTS_BINDING, null);
    }

    @Bean
    public RabbitAdmin edgeRabbitAdmin(CachingConnectionFactory edgeConnectionFactory,
                                       @Value("${graal.edge.broker.auto-startup:true}") boolean autoStartup) {
        RabbitAdmin admin = new RabbitAdmin(edgeConnectionFactory);
        // amq.topic is predeclared by the broker (an amq.* name is not declared): only the queue and the binding.
        admin.setIgnoreDeclarationExceptions(true);
        admin.setAutoStartup(autoStartup);
        return admin;
    }

    @Bean
    public EdgeBrokerSessions edgeBrokerSessions(RabbitAdmin edgeRabbitAdmin) {
        return new RabbitEdgeBrokerSessions(edgeRabbitAdmin);
    }

    @Bean
    public EdgeTransport edgeTransport(RabbitTemplate edgeRabbitTemplate) {
        return new RabbitEdgeTransport(edgeRabbitTemplate, 10_000);
    }

    @Bean
    public EdgePublisher edgePublisher(EdgeStore store, EdgeKeys keys, EdgeTransport edgeTransport, EdgeSettings settings,
                                       EdgeRunEvents runs, InstantFactory instantFactory,
                                       @Value("${graal.edge.broker.auto-startup:true}") boolean autoStartup) {
        EdgePublisher publisher = new EdgePublisher(store, keys, edgeTransport, settings, runs, instantFactory);
        publisher.setAutoStartup(autoStartup);
        return publisher;
    }

    @Bean
    public SimpleMessageListenerContainer edgeEventsListener(CachingConnectionFactory edgeConnectionFactory,
                                                             EdgeEventConsumer consumer,
                                                             @Value("${graal.edge.broker.auto-startup:true}") boolean autoStartup,
                                                             @Value("${graal.edge.consumer.concurrency:2}") int concurrency) {
        SimpleMessageListenerContainer container = new SimpleMessageListenerContainer(edgeConnectionFactory);
        container.setQueueNames(EdgeSettings.EVENTS_QUEUE);
        container.setConcurrentConsumers(Math.max(1, concurrency));
        container.setPrefetchCount(25);
        // MANUAL acknowledgement (EdgeEventsListener): reject(requeue) and not nack, the only one counted by
        // x-delivery-limit.
        container.setAcknowledgeMode(org.springframework.amqp.core.AcknowledgeMode.MANUAL);
        container.setDefaultRequeueRejected(true);
        container.setMissingQueuesFatal(false);
        container.setPossibleAuthenticationFailureFatal(false);
        container.setAutoStartup(autoStartup);
        container.setMessageListener(new EdgeEventsListener(consumer, Duration.ofSeconds(60), Duration.ofSeconds(1)));
        return container;
    }
}
