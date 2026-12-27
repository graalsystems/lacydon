package graal.systems.system.adapter;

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
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Map;

/**
 * Reads a Kafka or Pulsar stream WITHOUT changing anything: no consumer group, no durable subscription, no
 * offset committed. Bounded timeouts (5 s to connect, 10 s to read).
 */
public interface StreamInspectorAdapter {

    String KAFKA = "kafka";
    String PULSAR = "pulsar";

    /**
     * Where and how to reach the engine.
     *
     * @param engine      {@code kafka} or {@code pulsar}
     * @param bootstrap   Kafka: the {@code host:port} brokers; Pulsar: empty
     * @param adminUrl    Kafka: {@code null}; Pulsar: {@code http://host:8080}
     * @param clientProps Kafka: security properties (SASL, TLS), with nothing else
     * @param resolver    Kafka: the addresses of each host the reader is about to dial, the brokers that the cluster
     *                    announces included, or {@code UnknownHostException} where it must not go; Pulsar: {@code null}
     */
    record Endpoint(String engine, List<String> bootstrap, String adminUrl, Map<String, String> clientProps,
                    DestinationPolicy.Resolver resolver) {
    }

    boolean supports(String engine);

    /** {@code topic} {@code null}: the topics; otherwise its partitions and its {@code limit} last messages. */
    Mono<StreamInspection> inspect(Endpoint endpoint, String topic, int limit);
}
