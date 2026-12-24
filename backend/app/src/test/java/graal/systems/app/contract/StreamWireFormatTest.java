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
 * The contract's {@code Stream} schema (additions of 2026-10-19) and the REAL mapper speak the same language:
 * a body written according to the contract is read as a managed Kafka or Pulsar stream, and what the server
 * returns carries the names the contract declares. Before, {@code {"type":"pulsar"}} could not be read
 * (unregistered subtype) and {@code instance_type} came out as {@code instanceType}.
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
    @DisplayName("a managed Kafka stream written according to the contract is read, and comes back out under the contract names")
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
        // Each name emitted in the options is declared by the contract.
        json.path("options").propertyNames().forEach(name ->
                assertThat(properties("KafkaStreamOptions")).as("field %s of the Kafka options", name).contains(name));
        assertThat(properties("Stream")).contains("type", "options", "infrastructure_id", "status", "public_url", "version");
    }

    @Test
    @DisplayName("a managed Pulsar stream: {\"type\":\"pulsar\"} is read as PulsarOptions (unreachable before)")
    void pulsar() {
        Stream stream = MAPPER.readValue("""
                {"name":"events","type":"managed","infrastructure_id":"infra-1",
                 "options":{"type":"pulsar","instance_type":"G4"}}""", Stream.class);
        assertThat(stream.getOptions()).isInstanceOfSatisfying(PulsarOptions.class,
                o -> assertThat(o.getInstanceType()).isEqualTo("G4"));
        JsonNode json = MAPPER.valueToTree(stream);
        assertThat(json.path("options").path("type").asString()).isEqualTo("pulsar");
        assertThat(json.path("options").path("instance_type").asString()).isEqualTo("G4");
        json.path("options").propertyNames().forEach(name ->
                assertThat(properties("PulsarStreamOptions")).as("field %s of the Pulsar options", name).contains(name));
    }

    @Test
    @DisplayName("an external stream is read without options")
    void external() {
        Stream stream = MAPPER.readValue("{\"name\":\"amont\",\"type\":\"external\",\"username\":\"lecteur\"}", Stream.class);
        assertThat(stream.getType()).isEqualTo("external");
        assertThat(stream.getOptions()).isNull();
    }
}
