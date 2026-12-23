package graal.systems.system.stream;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.adapter.StreamInspectorAdapter;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** The stream readers (Kafka and Pulsar explorer); imported with the connection probes. */
@Configuration(proxyBeanMethods = false)
public class StreamInspectorConfig {

    @Bean
    StreamInspectorAdapter kafkaStreamInspector() {
        return new KafkaStreamInspector();
    }

    @Bean
    StreamInspectorAdapter pulsarStreamInspector() {
        return new PulsarStreamInspector();
    }
}
