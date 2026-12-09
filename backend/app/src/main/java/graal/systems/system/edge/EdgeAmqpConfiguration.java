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
 * Ce qui parle au broker (ADR 0085 : RabbitMQ 4, AMQP 0.9.1 vers {@code amq.topic}), SEULEMENT si
 * {@code graal.edge.enabled=true}. Le compte est un utilisateur INTERNE au broker
 * ({@code graal.edge.broker.username|password}, valeurs dans Infisical, jamais dans le dépôt), jamais
 * délégué au hook HTTP.
 *
 * <p>Broker absent : l'application démarre quand même. La connexion se fait au premier usage et se
 * reprend toute seule ; la file {@code graal.edge.events} (quorum) et sa liaison
 * {@code graal.v1.*.*.evt.#} sont déclarées à chaque connexion ({@link RabbitAdmin}) ; le consommateur
 * réessaie (ni file absente ni refus d'authentification ne l'arrêtent) ; l'éditeur garde les commandes
 * en file.</p>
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
                throw new IllegalStateException("graal.edge.broker.ssl : contexte TLS indisponible", e);
            }
        }
        log.info("Edge : broker AMQP {}:{} vhost {} (utilisateur {}{})", host, port, vhost, username, ssl ? ", TLS" : "");
        return factory;
    }

    @Bean
    public RabbitTemplate edgeRabbitTemplate(CachingConnectionFactory edgeConnectionFactory) {
        RabbitTemplate template = new RabbitTemplate(edgeConnectionFactory);
        template.setMandatory(false);
        return template;
    }

    /** La file des messages qu'on n'a pas pu traiter après {@code x-delivery-limit} livraisons. */
    public static final String EVENTS_DLQ = EdgeSettings.EVENTS_QUEUE + ".dlq";

    /**
     * L'échange de dead-letter, DÉDIÉ : l'échange par défaut ({@code ""}) exigeait le droit d'écrire sur
     * {@code amq.default}, que le chart n'accorde pas — la file n'était jamais déclarée et aucun événement
     * n'était consommé (preuve e2e du 2026-10-19). Ce nom tombe sous {@code graal.edge.*}, déjà accordé.
     */
    public static final String EVENTS_DLX = EdgeSettings.EVENTS_QUEUE + ".dlx";

    /**
     * La file quorum des événements, BORNÉE (revue sécurité, 2026-10-19) : au-delà de
     * {@code graal.edge.events.delivery-limit} livraisons (défaut 10), un message part en dead-letter
     * ({@link #EVENTS_DLQ}, par l'échange {@link #EVENTS_DLX}) au lieu d'être redonné sans fin — un message
     * empoisonné ne bloque plus les consommateurs de tous les locataires.
     *
     * <p><strong>Redéclaration.</strong> Les arguments d'une file quorum ne changent pas après coup : une
     * file {@code graal.edge.events} déclarée SANS eux (banc E0, {@code plat.py setup}) fait échouer la
     * déclaration ({@code PRECONDITION_FAILED}, arguments inéquivalents). Choix : le NOM reste (le lot E1
     * n'est déployé ni en dev ni en prod, aucune file n'y existe) ; l'échec est dit en ERROR avec le remède
     * ({@link #declarationRefused}), la file existante reste consommée, et RabbitMQ 4 la borne déjà à 20
     * livraisons par défaut (sans dead-letter : le message est alors écarté).</p>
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

    /** Une déclaration refusée par le broker : dite, avec le remède, au lieu d'un WARN noyé. */
    @org.springframework.context.event.EventListener
    public void declarationRefused(org.springframework.amqp.rabbit.core.DeclarationExceptionEvent event) {
        if (event.getDeclarable() instanceof Queue queue && queue.getName().startsWith(EdgeSettings.EVENTS_QUEUE)) {
            // Deux causes possibles, dites toutes les deux : un refus de droits (ACCESS_REFUSED) ou une file du même
            // nom déjà déclarée avec d'autres arguments (PRECONDITION_FAILED).
            log.error("Edge : la file {} n'a pas pu être déclarée avec ses arguments ({}) : {}. ACCESS_REFUSED → les droits "
                            + "du compte AMQP de graal-api (chart : configure/write/read sur graal.edge.*) ; PRECONDITION_FAILED → "
                            + "une file du même nom existe avec d'autres arguments : broker vide de messages en attente, "
                            + "rabbitmqctl delete_queue {} puis redémarrer graal-api (ou une policy dead-letter-exchange={} / "
                            + "dead-letter-routing-key={} / delivery-limit sur ce nom).",
                    queue.getName(), queue.getArguments(), rootMessage(event.getThrowable()), queue.getName(), EVENTS_DLX, EVENTS_DLQ);
        }
    }

    private static String rootMessage(Throwable t) {
        Throwable root = t;
        while (root != null && root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        return root == null ? "cause inconnue" : String.valueOf(root.getMessage());
    }

    @Bean
    public Binding edgeEventsBinding() {
        return new Binding(EdgeSettings.EVENTS_QUEUE, Binding.DestinationType.QUEUE, EdgeSettings.EXCHANGE, EdgeSettings.EVENTS_BINDING, null);
    }

    @Bean
    public RabbitAdmin edgeRabbitAdmin(CachingConnectionFactory edgeConnectionFactory,
                                       @Value("${graal.edge.broker.auto-startup:true}") boolean autoStartup) {
        RabbitAdmin admin = new RabbitAdmin(edgeConnectionFactory);
        // amq.topic est prédéclaré par le broker (un nom amq.* ne se déclare pas) : seules la file et la liaison.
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
        // Acquittement MANUEL (EdgeEventsListener) : reject(requeue) et non nack, seul compté par x-delivery-limit.
        container.setAcknowledgeMode(org.springframework.amqp.core.AcknowledgeMode.MANUAL);
        container.setDefaultRequeueRejected(true);
        container.setMissingQueuesFatal(false);
        container.setPossibleAuthenticationFailureFatal(false);
        container.setAutoStartup(autoStartup);
        container.setMessageListener(new EdgeEventsListener(consumer, Duration.ofSeconds(60), Duration.ofSeconds(1)));
        return container;
    }
}
