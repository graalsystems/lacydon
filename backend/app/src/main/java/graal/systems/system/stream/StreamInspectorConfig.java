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

/** Les lecteurs de flux (explorateur Kafka et Pulsar) ; importee avec les sondes de connexion. */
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
