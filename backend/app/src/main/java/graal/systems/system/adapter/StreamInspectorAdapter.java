package graal.systems.system.adapter;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.StreamInspection;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Map;

/**
 * Lit un flux Kafka ou Pulsar SANS rien changer : pas de groupe de consommateurs, pas d'abonnement durable, aucun
 * decalage valide. Delais bornes (5 s de connexion, 10 s de lecture).
 */
public interface StreamInspectorAdapter {

    String KAFKA = "kafka";
    String PULSAR = "pulsar";

    /**
     * Ou et comment joindre le moteur.
     *
     * @param engine      {@code kafka} ou {@code pulsar}
     * @param bootstrap   Kafka : les brokers {@code hote:port} ; Pulsar : vide
     * @param adminUrl    Pulsar : {@code http://hote:8080} ; Kafka : {@code null}
     * @param clientProps Kafka : proprietes de securite (SASL, TLS), sans rien d'autre
     */
    record Endpoint(String engine, List<String> bootstrap, String adminUrl, Map<String, String> clientProps) {
    }

    boolean supports(String engine);

    /** {@code topic} {@code null} : les sujets ; sinon ses partitions et ses {@code limit} derniers messages. */
    Mono<StreamInspection> inspect(Endpoint endpoint, String topic, int limit);
}
