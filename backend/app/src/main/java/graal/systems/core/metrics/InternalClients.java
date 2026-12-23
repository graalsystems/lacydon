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
 * The instrumentation of the INTERNAL WebClients of graal-api (MLflow, workspace kernels, endpoint servers):
 * client span and {@code traceparent} header, so that a trace follows the request into these services. The
 * two clients of the low-code service get their {@code traceparent} from the
 * {@code TraceparentPropagation} filter of PR #155 (structured logs): no duplicate here.
 *
 * <p><strong>Never a client towards a third party</strong> (Stripe, Teams, LLM provider, image registry,
 * public IP ranges, Keycloak): a {@code traceparent} has no business there. Those clients are built
 * by {@code WebClient.builder()} without a registry, hence without instrumentation.</p>
 *
 * <p>The {@code client.name} tag of {@code http.client.requests} would be the HOST — one per workspace
 * or per endpoint ({@code ws-<sig40>…}). It is replaced by the NAME of the service, bounded.</p>
 */
public final class InternalClients {

    private InternalClients() {
    }

    public static WebClient.Builder instrument(WebClient.Builder builder, ObservationRegistry registry, String service) {
        return builder.observationRegistry(registry == null ? ObservationRegistry.NOOP : registry)
                .observationConvention(new NamedClientConvention(service));
    }

    /** {@code client.name} = the service, not the host. */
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
