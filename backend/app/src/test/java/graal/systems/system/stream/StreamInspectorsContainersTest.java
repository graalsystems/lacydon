package graal.systems.system.stream;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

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
 * Les deux lecteurs de flux contre de VRAIS moteurs : Kafka (KRaft, {@code apache/kafka}) et Pulsar (standalone).
 * Lecture seule : apres l'inspection, Kafka n'a cree AUCUN groupe de consommateurs. Se saute sans Docker.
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
        return new Endpoint("kafka", List.of(kafka.getBootstrapServers()), null, Map.of());
    }

    @Test
    @DisplayName("Kafka : les sujets, puis les derniers messages d'un sujet, sans creer de groupe")
    void kafka() throws Exception {
        Properties props = new Properties();
        props.put("bootstrap.servers", kafka.getBootstrapServers());
        props.put("key.serializer", StringSerializer.class.getName());
        props.put("value.serializer", StringSerializer.class.getName());
        String big = "x".repeat(StreamInspection.MAX_VALUE_BYTES + 500);
        try (KafkaProducer<String, String> producer = new KafkaProducer<>(props)) {
            for (int i = 0; i < 5; i++) {
                producer.send(new ProducerRecord<>("commandes", "k" + i, "{\"n\":" + i + "}")).get();
            }
            producer.send(new ProducerRecord<>("commandes", "gros", big)).get();
            producer.send(new ProducerRecord<>("vide", "k", "v")).get();
        }
        StreamInspection topics = new KafkaStreamInspector().inspect(kafkaEndpoint(), null, 20).block();
        assertThat(topics.getEngine()).isEqualTo("kafka");
        assertThat(topics.getTopics()).extracting(StreamInspection.Topic::getName).contains("commandes", "vide");

        StreamInspection page = new KafkaStreamInspector().inspect(kafkaEndpoint(), "commandes", 3).block();
        assertThat(page.getPartitions()).hasSize(1);
        assertThat(page.getPartitions().get(0).getEndOffset()).isEqualTo(6L);
        assertThat(page.getMessages()).hasSize(3);
        // Les plus recents d'abord : « gros » (coupe a 4 Kio), puis k4, k3.
        StreamInspection.Message latest = page.getMessages().get(0);
        assertThat(latest.getKey()).isEqualTo("gros");
        assertThat(latest.isValueTruncated()).isTrue();
        assertThat(latest.getValue()).hasSize(StreamInspection.MAX_VALUE_BYTES);
        assertThat(latest.getValueSize()).isEqualTo(big.length());
        assertThat(page.getMessages().get(1).getValue()).isEqualTo("{\"n\":4}");

        StreamInspection limited = new KafkaStreamInspector().inspect(kafkaEndpoint(), "commandes", 1000).block();
        assertThat(limited.getMessages()).hasSizeLessThanOrEqualTo(StreamInspection.MAX_LIMIT);

        try (Admin admin = Admin.create(Map.<String, Object>of("bootstrap.servers", kafka.getBootstrapServers()))) {
            assertThat(admin.listConsumerGroups().all().get()).as("aucun groupe de consommateurs cree").isEmpty();
        }
    }

    @Test
    @DisplayName("Kafka : un broker injoignable devient 502 STREAM_UNAVAILABLE dans le delai de connexion")
    void kafkaUnreachable() {
        long start = System.nanoTime();
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> new KafkaStreamInspector()
                        .inspect(new Endpoint("kafka", List.of("127.0.0.1:1"), null, Map.of()), null, 20).block())
                .isInstanceOf(graal.systems.core.InternalException.class);
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(20));
    }

    @Test
    @DisplayName("Pulsar : les sujets, puis les derniers messages d'un sujet (administration REST)")
    void pulsarTopics() throws Exception {
        for (int i = 0; i < 3; i++) {
            Container.ExecResult r = pulsar.execInContainer("bin/pulsar-client", "produce", "persistent://public/default/commandes",
                    "-m", "{\"n\":" + i + "}");
            assertThat(r.getExitCode()).as(r.getStderr()).isZero();
        }
        Endpoint endpoint = new Endpoint("pulsar", List.of(), pulsar.getHttpServiceUrl(), Map.of());
        StreamInspection topics = new PulsarStreamInspector().inspect(endpoint, null, 20).block();
        assertThat(topics.getEngine()).isEqualTo("pulsar");
        assertThat(topics.getTopics()).extracting(StreamInspection.Topic::getName)
                .anyMatch(name -> name.endsWith("/commandes"));
        String topic = topics.getTopics().stream().map(StreamInspection.Topic::getName)
                .filter(name -> name.endsWith("/commandes")).findFirst().orElseThrow();

        StreamInspection page = new PulsarStreamInspector().inspect(endpoint, topic, 2).block();
        assertThat(page.getPartitions()).hasSize(1);
        assertThat(page.getMessages()).hasSize(2);
        assertThat(page.getMessages()).extracting(StreamInspection.Message::getValue)
                .allSatisfy(v -> assertThat(v).startsWith("{\"n\":"));

        // Aucun abonnement durable cree par l'inspection.
        Container.ExecResult subs = pulsar.execInContainer("bin/pulsar-admin", "topics", "subscriptions", "persistent://public/default/commandes");
        assertThat(subs.getStdout().trim()).isEmpty();
    }
}
