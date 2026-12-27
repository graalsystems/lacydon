package graal.systems.system.stream;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.net.DestinationPolicy;
import org.apache.kafka.clients.ApiVersions;
import org.apache.kafka.clients.ClientUtils;
import org.apache.kafka.clients.KafkaClient;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.internals.ConsumerDelegateCreator;
import org.apache.kafka.clients.consumer.internals.ConsumerMetadata;
import org.apache.kafka.clients.consumer.internals.ConsumerUtils;
import org.apache.kafka.clients.consumer.internals.SubscriptionState;
import org.apache.kafka.common.internals.ClusterResourceListeners;
import org.apache.kafka.common.metrics.Metrics;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.utils.LogContext;
import org.apache.kafka.common.utils.Time;

import java.util.List;
import java.util.Properties;

/**
 * A Kafka consumer whose every connection goes through a resolver of ours. The servers of the configuration only open
 * the conversation: the client then reads from the brokers they ANNOUNCE, which graal-api did not choose, so the
 * destination rule has to apply to those too.
 *
 * <p>The library has no setting for it, but takes a resolver when its network client is built. This is what the
 * constructor of {@code KafkaConsumer} does, with that one difference; the classes used are public and internal to the
 * library, so a new version of it is checked by {@code KafkaAnnouncedBrokersTest}.</p>
 *
 * <p>One thing is lost: what our network client learns of the versions a broker supports, the consumer does not see.
 * It asks for it only when a partition changes leader in the middle of a read, which then fails on its time limit.</p>
 */
final class GuardedKafkaConsumer {

    /** Requests in flight per connection: the value of the library's own consumer. */
    private static final int IN_FLIGHT = 100;

    private GuardedKafkaConsumer() {
    }

    static Consumer<byte[], byte[]> open(Properties properties, DestinationPolicy.Resolver resolver) {
        ConsumerConfig config = new ConsumerConfig(properties);
        String clientId = config.getString(ConsumerConfig.CLIENT_ID_CONFIG);
        LogContext logs = new LogContext("[Consumer clientId=" + clientId + "] ");
        SubscriptionState subscriptions = ConsumerUtils.createSubscriptionState(config, logs);
        ConsumerMetadata metadata = new ConsumerMetadata(config, subscriptions, logs, new ClusterResourceListeners());
        metadata.bootstrap(ClientUtils.parseAndValidateAddresses(config));
        KafkaClient client = ClientUtils.createNetworkClient(config, clientId, new Metrics(Time.SYSTEM), "consumer", logs,
                new ApiVersions(), Time.SYSTEM, IN_FLIGHT, config.getInt(ConsumerConfig.REQUEST_TIMEOUT_MS_CONFIG),
                metadata, null, resolver::resolve, null, null);
        return new ConsumerDelegateCreator().create(logs, Time.SYSTEM, config, new ByteArrayDeserializer(),
                new ByteArrayDeserializer(), client, subscriptions, metadata, List.of());
    }
}
