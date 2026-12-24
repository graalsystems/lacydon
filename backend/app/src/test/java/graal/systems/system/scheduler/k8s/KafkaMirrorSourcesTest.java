package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.ExternalKafkaOptions;
import graal.systems.system.KafkaMirrorOptions;
import graal.systems.system.KafkaOptions;
import graal.systems.system.PulsarOptions;
import graal.systems.system.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The model of a kafka-mirror run (ADR 0105, lot H10): MM2 configuration, SASL clusters, egress brokers. */
class KafkaMirrorSourcesTest {

    static Stream externalSasl() {
        ExternalKafkaOptions o = new ExternalKafkaOptions();
        o.setBootstrapServers(List.of("k1.corp.example:9093", "k2.corp.example:9093"));
        o.setSecurityProtocol("SASL_SSL");
        o.setSaslMechanism("SCRAM-SHA-512");
        Stream s = new Stream();
        s.setId("src");
        s.setType("external");
        s.setUsername("etl");
        s.setOptions(o);
        return s;
    }

    static Stream managed() {
        Stream s = new Stream();
        s.setId("dst");
        s.setType("managed");
        s.setOptions(new KafkaOptions());
        s.setPublicUrl("kafka-abc.graal-run.svc:9092");
        return s;
    }

    static KafkaMirrorOptions options() {
        KafkaMirrorOptions o = new KafkaMirrorOptions();
        o.setSourceStreamId("src");
        o.setTargetStreamId("dst");
        o.setTopics(List.of("ventes\\..*", "orders"));
        o.setSourcePasswordEnv("KAFKA_SRC_PASSWORD");
        return o;
    }

    @Test
    @DisplayName("external SASL to managed: MM2 in IdentityReplicationPolicy, JAAS left to the run, only the EXTERNAL brokers in the egress")
    @SuppressWarnings("unchecked")
    void externalToManaged() {
        Map<String, Object> model = KafkaMirrorSources.build(options(), externalSasl(), managed());
        List<String> lines = (List<String>) model.get("lines");
        assertThat(lines).contains("source->target.topics=ventes\\\\..*|orders",
                "source.bootstrap.servers=k1.corp.example:9093,k2.corp.example:9093", "source.security.protocol=SASL_SSL",
                "source.sasl.mechanism=SCRAM-SHA-512", "target.bootstrap.servers=kafka-abc.graal-run.svc:9092",
                "replication.policy.class=org.apache.kafka.connect.mirror.IdentityReplicationPolicy");
        assertThat(lines).noneMatch(l -> l.contains("jaas"));
        assertThat((List<Map<String, Object>>) model.get("sasl")).containsExactly(
                Map.of("alias", "source", "mechanism", "SCRAM-SHA-512", "username", "etl", "passwordEnv", "KAFKA_SRC_PASSWORD"));
        assertThat(KafkaMirrorSources.destinations(Map.of(KafkaMirrorSources.MODEL, model)))
                .as("the managed stream goes through its own NetworkPolicy, not through the run's destinations")
                .containsExactly("k1.corp.example:9093", "k2.corp.example:9093");
        assertThat(model).containsEntry("durationSeconds", 3600);
    }

    @Test
    @DisplayName("managed to managed (dev, 2026-11-05): no destination, hence no refusal from the execution namespace at launch")
    @SuppressWarnings("unchecked")
    void managedToManagedIsNotRefusedAtLaunch() {
        Stream source = managed();
        source.setId("src");
        source.setPublicUrl("kafka-src.graal-run.svc:9092");
        Map<String, Object> model = KafkaMirrorSources.build(options(), source, managed());
        java.util.Set<String> destinations = new java.util.LinkedHashSet<>(
                KafkaMirrorSources.destinations(Map.of(KafkaMirrorSources.MODEL, model)));
        assertThat(destinations).isEmpty();
        // What KubernetesJobSchedulerAdapter does with the destinations: before, 400 RUN_CONNECTION_INVALID
        // "A run cannot open a connection to the namespace graal-run".
        assertThat(graal.systems.system.RunConnections.namespaceRules(
                graal.systems.system.RunConnections.classify(destinations).clusterPorts(), List.of("graal-run", "graal", "nginx")))
                .isEmpty();
        assertThat((List<String>) model.get("lines")).contains("source.bootstrap.servers=kafka-src.graal-run.svc:9092",
                "target.bootstrap.servers=kafka-abc.graal-run.svc:9092");
    }

    @Test
    @DisplayName("explicit refusals: SASL without a job secret, Pulsar stream, managed stream without an address")
    void refusals() {
        KafkaMirrorOptions noSecret = options();
        noSecret.setSourcePasswordEnv(null);
        assertThatThrownBy(() -> KafkaMirrorSources.build(noSecret, externalSasl(), managed())).hasMessageContaining("source_password_env");
        Stream pulsar = managed();
        pulsar.setOptions(new PulsarOptions());
        assertThatThrownBy(() -> KafkaMirrorSources.build(options(), externalSasl(), pulsar)).hasMessageContaining("neither an external Kafka");
        Stream stopped = managed();
        stopped.setPublicUrl(null);
        assertThatThrownBy(() -> KafkaMirrorSources.build(options(), externalSasl(), stopped)).hasMessageContaining("dst");
    }
}
