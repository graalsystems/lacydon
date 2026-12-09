package graal.systems.app.contract;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.KafkaOptions;
import graal.systems.system.PulsarOptions;
import graal.systems.system.Stream;
import graal.systems.system.json.CoreJacksonConfigurer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.io.InputStream;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Le schéma {@code Stream} du contrat (additions du 2026-10-19) et le mapper RÉEL parlent la même langue :
 * un corps écrit selon le contrat se lit en flux géré Kafka ou Pulsar, et ce que le serveur rend porte
 * les noms que le contrat déclare. Avant, {@code {"type":"pulsar"}} ne se lisait pas (sous-type non
 * enregistré) et {@code instance_type} sortait en {@code instanceType}.
 */
class StreamWireFormatTest {

    private static final ObjectMapper MAPPER = mapper();

    private static ObjectMapper mapper() {
        JsonMapper.Builder builder = JsonMapper.builder();
        CoreJacksonConfigurer.configure(builder);
        return builder.build();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> schema(String name) {
        try (InputStream in = StreamWireFormatTest.class.getClassLoader().getResourceAsStream("merged.yaml")) {
            Map<String, Object> doc = new Yaml().load(in);
            return (Map<String, Object>) ((Map<String, Object>) ((Map<String, Object>) doc.get("components")).get("schemas")).get(name);
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    @SuppressWarnings("unchecked")
    private static java.util.Set<String> properties(String name) {
        return ((Map<String, Object>) schema(name).get("properties")).keySet();
    }

    @Test
    @DisplayName("un flux Kafka géré écrit selon le contrat se lit, et ressort sous les noms du contrat")
    void kafka() {
        Stream stream = MAPPER.readValue("""
                {"name":"mesures","type":"managed","infrastructure_id":"infra-1",
                 "options":{"type":"kafka","broker_instance_type":"G4","number_brokers":1,
                            "conf":{"log.retention.hours":"24"}}}""", Stream.class);
        assertThat(stream.getType()).isEqualTo("managed");
        assertThat(stream.getInfrastructureId()).isEqualTo("infra-1");
        assertThat(stream.getOptions()).isInstanceOfSatisfying(KafkaOptions.class, o -> {
            assertThat(o.getBrokerInstanceType()).isEqualTo("G4");
            assertThat(o.getNumberBrokers()).isEqualTo(1);
            assertThat(o.getConf()).containsEntry("log.retention.hours", "24");
        });
        stream.setPublicUrl("st-x.graal-run.svc:9092");
        stream.setStatus("starting");
        JsonNode json = MAPPER.valueToTree(stream);
        assertThat(json.path("options").path("type").asString()).isEqualTo("kafka");
        assertThat(json.path("public_url").asString()).isEqualTo("st-x.graal-run.svc:9092");
        assertThat(json.has("infrastructure_id")).isTrue();
        // Chaque nom émis dans les options est déclaré par le contrat.
        json.path("options").propertyNames().forEach(name ->
                assertThat(properties("KafkaStreamOptions")).as("champ %s des options Kafka", name).contains(name));
        assertThat(properties("Stream")).contains("type", "options", "infrastructure_id", "status", "public_url", "version");
    }

    @Test
    @DisplayName("un flux Pulsar géré : {\"type\":\"pulsar\"} se lit en PulsarOptions (inatteignable avant)")
    void pulsar() {
        Stream stream = MAPPER.readValue("""
                {"name":"evenements","type":"managed","infrastructure_id":"infra-1",
                 "options":{"type":"pulsar","instance_type":"G4"}}""", Stream.class);
        assertThat(stream.getOptions()).isInstanceOfSatisfying(PulsarOptions.class,
                o -> assertThat(o.getInstanceType()).isEqualTo("G4"));
        JsonNode json = MAPPER.valueToTree(stream);
        assertThat(json.path("options").path("type").asString()).isEqualTo("pulsar");
        assertThat(json.path("options").path("instance_type").asString()).isEqualTo("G4");
        json.path("options").propertyNames().forEach(name ->
                assertThat(properties("PulsarStreamOptions")).as("champ %s des options Pulsar", name).contains(name));
    }

    @Test
    @DisplayName("un flux externe se lit sans options")
    void external() {
        Stream stream = MAPPER.readValue("{\"name\":\"amont\",\"type\":\"external\",\"username\":\"lecteur\"}", Stream.class);
        assertThat(stream.getType()).isEqualTo("external");
        assertThat(stream.getOptions()).isNull();
    }
}
