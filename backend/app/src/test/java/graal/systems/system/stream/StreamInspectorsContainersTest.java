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
import graal.systems.system.StreamInspection;
import graal.systems.system.adapter.StreamInspectorAdapter.Endpoint;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.Container;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.pulsar.PulsarContainer;
import org.testcontainers.utility.DockerImageName;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The two stream readers against REAL engines: Kafka (KRaft, {@code apache/kafka}) and Pulsar (standalone).
 * Read-only: after inspection, Kafka has created NO consumer group. Skips itself without Docker.
 */
@org.testcontainers.junit.jupiter.Testcontainers(disabledWithoutDocker = true)
class StreamInspectorsContainersTest {

    static KafkaContainer kafka;
    static PulsarContainer pulsar;

    @BeforeAll
    static void start() {
        kafka = new KafkaContainer(DockerImageName.parse("apache/kafka:3.9.1"));
        kafka.start();
        pulsar = new PulsarContainer(DockerImageName.parse("apachepulsar/pulsar:4.0.4"));
        pulsar.start();
    }

    @AfterAll
    static void stop() {
        if (kafka != null) {
            kafka.stop();
        }
        if (pulsar != null) {
            pulsar.stop();
        }
    }

    private static Endpoint kafkaEndpoint() {
        return new Endpoint("kafka", List.of(kafka.getBootstrapServers()), null, Map.of(), DestinationPolicy.DNS);
    }

    @Test
    @DisplayName("Kafka: the topics, then the latest messages of a topic, without creating a group")
    void kafka() throws Exception {
        Properties props = new Properties();
        props.put("bootstrap.servers", kafka.getBootstrapServers());
        props.put("key.serializer", StringSerializer.class.getName());
        props.put("value.serializer", StringSerializer.class.getName());
        String big = "x".repeat(StreamInspection.MAX_VALUE_BYTES + 500);
        try (KafkaProducer<String, String> producer = new KafkaProducer<>(props)) {
            for (int i = 0; i < 5; i++) {
                producer.send(new ProducerRecord<>("orders", "k" + i, "{\"n\":" + i + "}")).get();
            }
            producer.send(new ProducerRecord<>("orders", "large", big)).get();
            producer.send(new ProducerRecord<>("empty", "k", "v")).get();
        }
        StreamInspection topics = new KafkaStreamInspector().inspect(kafkaEndpoint(), null, 20).block();
        assertThat(topics.getEngine()).isEqualTo("kafka");
        assertThat(topics.getTopics()).extracting(StreamInspection.Topic::getName).contains("orders", "empty");

        StreamInspection page = new KafkaStreamInspector().inspect(kafkaEndpoint(), "orders", 3).block();
        assertThat(page.getPartitions()).hasSize(1);
        assertThat(page.getPartitions().get(0).getEndOffset()).isEqualTo(6L);
        assertThat(page.getMessages()).hasSize(3);
        // The most recent first: "large" (cut at 4 KiB), then k4, k3.
        StreamInspection.Message latest = page.getMessages().get(0);
        assertThat(latest.getKey()).isEqualTo("large");
        assertThat(latest.isValueTruncated()).isTrue();
        assertThat(latest.getValue()).hasSize(StreamInspection.MAX_VALUE_BYTES);
        assertThat(latest.getValueSize()).isEqualTo(big.length());
        assertThat(page.getMessages().get(1).getValue()).isEqualTo("{\"n\":4}");

        StreamInspection limited = new KafkaStreamInspector().inspect(kafkaEndpoint(), "orders", 1000).block();
        assertThat(limited.getMessages()).hasSizeLessThanOrEqualTo(StreamInspection.MAX_LIMIT);

        try (Admin admin = Admin.create(Map.<String, Object>of("bootstrap.servers", kafka.getBootstrapServers()))) {
            assertThat(admin.listConsumerGroups().all().get()).as("no consumer group created").isEmpty();
        }
    }

    @Test
    @DisplayName("Kafka: an unreachable broker becomes 502 STREAM_UNAVAILABLE within the connect timeout")
    void kafkaUnreachable() {
        long start = System.nanoTime();
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> new KafkaStreamInspector()
                        .inspect(new Endpoint("kafka", List.of("127.0.0.1:1"), null, Map.of(), DestinationPolicy.DNS), null, 20).block())
                .isInstanceOf(graal.systems.core.InternalException.class);
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(20));
    }

    @Test
    @DisplayName("Pulsar: the topics, then the latest messages of a topic (REST administration)")
    void pulsarTopics() throws Exception {
        for (int i = 0; i < 3; i++) {
            Container.ExecResult r = pulsar.execInContainer("bin/pulsar-client", "produce", "persistent://public/default/orders",
                    "-m", "{\"n\":" + i + "}");
            assertThat(r.getExitCode()).as(r.getStderr()).isZero();
        }
        Endpoint endpoint = new Endpoint("pulsar", List.of(), pulsar.getHttpServiceUrl(), Map.of(), null);
        StreamInspection topics = new PulsarStreamInspector().inspect(endpoint, null, 20).block();
        assertThat(topics.getEngine()).isEqualTo("pulsar");
        assertThat(topics.getTopics()).extracting(StreamInspection.Topic::getName)
                .anyMatch(name -> name.endsWith("/orders"));
        String topic = topics.getTopics().stream().map(StreamInspection.Topic::getName)
                .filter(name -> name.endsWith("/orders")).findFirst().orElseThrow();

        StreamInspection page = new PulsarStreamInspector().inspect(endpoint, topic, 2).block();
        assertThat(page.getPartitions()).hasSize(1);
        assertThat(page.getMessages()).hasSize(2);
        assertThat(page.getMessages()).extracting(StreamInspection.Message::getValue)
                .allSatisfy(v -> assertThat(v).startsWith("{\"n\":"));

        // No durable subscription created by the inspection.
        Container.ExecResult subs = pulsar.execInContainer("bin/pulsar-admin", "topics", "subscriptions", "persistent://public/default/orders");
        assertThat(subs.getStdout().trim()).isEmpty();
    }
}
