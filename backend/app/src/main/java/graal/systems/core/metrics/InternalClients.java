package graal.systems.core.metrics;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import io.micrometer.common.KeyValue;
import io.micrometer.observation.ObservationRegistry;
import org.springframework.web.reactive.function.client.ClientRequestObservationContext;
import org.springframework.web.reactive.function.client.DefaultClientRequestObservationConvention;
import org.springframework.web.reactive.function.client.WebClient;

/**
 * L'instrumentation des WebClient INTERNES de graal-api (MLflow, noyaux d'espaces, serveurs d'endpoints) :
 * span client et en-tête {@code traceparent}, pour qu'une trace suive la requête dans ces services. Les
 * deux clients du service low-code reçoivent leur {@code traceparent} par le filtre
 * {@code TraceparentPropagation} de la PR #155 (journaux structurés) : pas de doublon ici.
 *
 * <p><strong>Jamais un client vers un tiers</strong> (Stripe, Teams, fournisseur LLM, registre d'images,
 * plages d'IP publiques, Keycloak) : un {@code traceparent} n'a rien à y faire. Ces clients sont construits
 * par {@code WebClient.builder()} sans registre, donc sans instrumentation.</p>
 *
 * <p>Le tag {@code client.name} de {@code http.client.requests} vaudrait l'HÔTE — un par espace de travail
 * ou par endpoint ({@code ws-<sig40>…}). Il est remplacé par le NOM du service, borné.</p>
 */
public final class InternalClients {

    private InternalClients() {
    }

    public static WebClient.Builder instrument(WebClient.Builder builder, ObservationRegistry registry, String service) {
        return builder.observationRegistry(registry == null ? ObservationRegistry.NOOP : registry)
                .observationConvention(new NamedClientConvention(service));
    }

    /** {@code client.name} = le service, pas l'hôte. */
    static final class NamedClientConvention extends DefaultClientRequestObservationConvention {

        private final String service;

        NamedClientConvention(String service) {
            this.service = service;
        }

        @Override
        protected KeyValue clientName(ClientRequestObservationContext context) {
            return KeyValue.of("client.name", this.service);
        }
    }
}
