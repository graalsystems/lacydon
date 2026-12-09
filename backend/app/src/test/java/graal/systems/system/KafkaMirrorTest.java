package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.InternalException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** H10 (ADR 0105) : un Kafka externe raccordé et le type de job kafka-mirror, validés à l'écriture. */
class KafkaMirrorTest {

    private static ExternalKafkaOptions external(String protocol, String mechanism, String... brokers) {
        ExternalKafkaOptions o = new ExternalKafkaOptions();
        o.setBootstrapServers(List.of(brokers));
        o.setSecurityProtocol(protocol);
        o.setSaslMechanism(mechanism);
        return o;
    }

    @Test
    @DisplayName("Kafka externe : brokers normalisés et dédoublonnés, PLAINTEXT par défaut, SASL exige un mécanisme connu")
    void externalKafka() {
        ExternalKafkaOptions plain = external(null, null, "K1.corp.example:9092", "k1.corp.example:9092", " k2.corp.example:9093 ");
        ExternalKafka.normalize(plain);
        assertThat(plain.getBootstrapServers()).containsExactly("k1.corp.example:9092", "k2.corp.example:9093");
        assertThat(plain.getSecurityProtocol()).isEqualTo("PLAINTEXT");
        ExternalKafkaOptions sasl = external("sasl_ssl", "scram-sha-512", "k1:9093");
        sasl.setSaslUsername(" etl ");
        ExternalKafka.normalize(sasl);
        assertThat(sasl.getSaslMechanism()).isEqualTo("SCRAM-SHA-512");
        assertThat(sasl.getSaslUsername()).isEqualTo("etl");
        for (ExternalKafkaOptions bad : List.of(external(null, null), external(null, null, "k1"), external(null, null, "k1:99999"),
                external(null, null, "k1:9092;rm"), external("SASL_SSL", null, "k1:9093"), external("SASL_SSL", "GSSAPI", "k1:9093"),
                external("PLAINTEXT", "PLAIN", "k1:9092"), external("TLS", null, "k1:9092"))) {
            assertThatThrownBy(() -> ExternalKafka.normalize(bad)).isInstanceOf(InternalException.class);
        }
    }

    private static Job mirror(String source, String target, List<String> topics) {
        KafkaMirrorOptions o = new KafkaMirrorOptions();
        o.setSourceStreamId(source);
        o.setTargetStreamId(target);
        o.setTopics(topics);
        Job job = new Job();
        job.setOptions(o);
        return job;
    }

    @Test
    @DisplayName("kafka-mirror : deux flux distincts, 1 à 50 sujets en expressions régulières simples, durée bornée")
    void mirrorJob() {
        Job ok = mirror(" s-1 ", "s-2", List.of("ventes\\..*", "ventes\\..*", "commandes"));
        KafkaMirror.normalize(ok);
        KafkaMirrorOptions o = (KafkaMirrorOptions) ok.getOptions();
        assertThat(o.getSourceStreamId()).isEqualTo("s-1");
        assertThat(o.getTopics()).containsExactly("ventes\\..*", "commandes");
        for (Job bad : List.of(mirror("s-1", "s-1", List.of("a")), mirror("s-1", "s-2", List.of()),
                mirror("s-1", "s-2", List.of("a\nb=c")), mirror("s-1", "s-2", List.of("(unclosed")), mirror(null, "s-2", List.of("a")))) {
            assertThatThrownBy(() -> KafkaMirror.normalize(bad)).isInstanceOf(InternalException.class);
        }
        Job longRun = mirror("s-1", "s-2", List.of("a"));
        ((KafkaMirrorOptions) longRun.getOptions()).setDurationSeconds(30);
        assertThatThrownBy(() -> KafkaMirror.normalize(longRun)).hasMessageContaining("duration_seconds");
        Job env = mirror("s-1", "s-2", List.of("a"));
        ((KafkaMirrorOptions) env.getOptions()).setSourcePasswordEnv("PW; rm");
        assertThatThrownBy(() -> KafkaMirror.normalize(env)).hasMessageContaining("password_env");
    }
}
