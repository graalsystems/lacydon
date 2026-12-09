package graal.systems.core.metrics;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.sun.net.httpserver.HttpServer;
import io.micrometer.common.KeyValue;
import io.micrometer.common.KeyValues;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import io.micrometer.observation.ObservationRegistry;
import io.micrometer.observation.contextpropagation.ObservationThreadLocalAccessor;
import io.micrometer.observation.tck.TestObservationRegistry;
import io.micrometer.observation.transport.SenderContext;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static io.micrometer.observation.tck.TestObservationRegistryAssert.assertThat;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * F9.8 : les spans métier ({@link GraalObservations}) — nom sous {@code graal.trace}, attributs à
 * FAIBLE cardinalité (bornés, ceux des métriques) séparés des attributs à FORTE cardinalité (run,
 * locataire : span seulement) — et l'instrumentation des seuls clients internes ({@link InternalClients}).
 */
class GraalObservationsTest {

    @Test
    @DisplayName("un Mono observé : nom, attributs faible et forte cardinalité, complétés à la valeur et à la fin")
    void lowAndHighCardinalityAreSeparated() {
        TestObservationRegistry registry = TestObservationRegistry.create();

        String value = GraalObservations.observe(registry, GraalObservations.RUN_LAUNCH, "run launch",
                KeyValues.empty(), KeyValues.of(GraalObservations.kv(GraalObservations.TENANT_ID, "acme")),
                (observation, run) -> observation.highCardinalityKeyValue(GraalObservations.kv(GraalObservations.RUN_ID, run)),
                observation -> observation.lowCardinalityKeyValue(GraalObservations.kv("graal.run.type", "spark")),
                () -> Mono.just("run-42")).block();

        assertThat(value).isEqualTo("run-42");
        assertThat(registry).hasSingleObservationThat()
                .hasNameEqualTo("graal.trace.run.launch")
                .hasContextualNameEqualTo("run launch")
                .hasLowCardinalityKeyValue("graal.run.type", "spark")
                .hasHighCardinalityKeyValue("graal.run.id", "run-42")
                .hasHighCardinalityKeyValue("graal.tenant.id", "acme")
                .doesNotHaveLowCardinalityKeyValueWithKey("graal.run.id")
                .doesNotHaveLowCardinalityKeyValueWithKey("graal.tenant.id")
                .hasBeenStarted()
                .hasBeenStopped();
    }

    @Test
    @DisplayName("une erreur est notée sur le span et remonte ; un span imbriqué a pour parent celui du contexte Reactor")
    void errorsAndNesting() {
        TestObservationRegistry registry = TestObservationRegistry.create();
        assertThatThrownBy(() -> GraalObservations.observe(registry, GraalObservations.K8S_RUN_SUBMIT, "k8s run submit",
                KeyValues.empty(), KeyValues.empty(), null, null, () -> Mono.error(new IllegalStateException("apiserver"))).block())
                .hasMessageContaining("apiserver");
        assertThat(registry).hasObservationWithNameEqualTo("graal.trace.k8s.run.submit").that()
                .hasError();

        TestObservationRegistry nested = TestObservationRegistry.create();
        GraalObservations.observe(nested, GraalObservations.RUN_LAUNCH, "run launch", KeyValues.empty(), KeyValues.empty(), null, null,
                () -> GraalObservations.observe(nested, GraalObservations.K8S_RUN_SUBMIT, "k8s run submit",
                        KeyValues.empty(), KeyValues.empty(), null, null, () -> Mono.deferContextual(ctx -> {
                            Observation current = ctx.get(ObservationThreadLocalAccessor.KEY);
                            return Mono.just(current.getContext().getName());
                        }))).block();
        assertThat(nested).hasObservationWithNameEqualTo("graal.trace.k8s.run.submit").that()
                .hasParentObservationContextMatching(parent -> parent.getName().equals("graal.trace.run.launch"));
    }

    @Test
    @DisplayName("sans registre (tests construits à la main) : rien n'est observé, le Mono passe tel quel")
    void noopRegistryPassesThrough() {
        assertThat(GraalObservations.observe(ObservationRegistry.NOOP, GraalObservations.LLM_REQUEST, "llm request",
                KeyValues.empty(), KeyValues.empty(), null, null, () -> Mono.just(1)).block()).isEqualTo(1);
        assertThat(GraalObservations.kv("k", null)).isEqualTo(KeyValue.of("k", "unknown"));
    }

    @Test
    @DisplayName("un client INTERNE porte le traceparent (et client.name = le service, pas l'hôte) ; un client nu, non")
    void onlyInternalClientsPropagate() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        List<String> traceparents = new CopyOnWriteArrayList<>();
        server.createContext("/", exchange -> {
            String header = exchange.getRequestHeaders().getFirst("traceparent");
            traceparents.add(header == null ? "" : header);
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
        });
        server.start();
        try {
            TestObservationRegistry registry = TestObservationRegistry.create();
            // Le rôle du gestionnaire de propagation de Micrometer Tracing : écrire l'en-tête sur la requête.
            registry.observationConfig().observationHandler(new ObservationHandler<SenderContext<Object>>() {
                @Override
                public void onStart(SenderContext<Object> context) {
                    context.getSetter().set(context.getCarrier(), "traceparent", "00-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-01");
                }

                @Override
                public boolean supportsContext(Observation.Context context) {
                    return context instanceof SenderContext<?>;
                }
            });
            String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/api/2.0/mlflow/experiments/get?experiment_id=7";

            InternalClients.instrument(WebClient.builder(), registry, "mlflow").build().get().uri(url).retrieve().toBodilessEntity().block();
            WebClient.builder().build().get().uri(url).retrieve().toBodilessEntity().block();

            assertThat(traceparents).containsExactly("00-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-01", "");
            assertThat(registry).hasSingleObservationThat()
                    .hasNameEqualTo("http.client.requests")
                    .hasLowCardinalityKeyValue("client.name", "mlflow");
        } finally {
            server.stop(0);
        }
    }
}
