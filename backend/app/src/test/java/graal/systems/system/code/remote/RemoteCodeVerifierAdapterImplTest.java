package graal.systems.system.code.remote;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import graal.systems.core.InternalException;
import graal.systems.core.Tenant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import reactor.test.StepVerifier;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * L'appel au service low-code — {@code docs/handoff/J2.md} §2ter, point 1, et
 * {@code docs/adr/0009-lowcode-service-sans-etat.md}.
 *
 * <p>Un vrai serveur HTTP (celui du JDK, aucune dependance ajoutee) sur un vrai port : c'est le
 * seul moyen de prouver ce qui part sur le fil — la route, le corps, et surtout
 * <strong>l'absence</strong> d'en-tetes {@code Authorization} et {@code X-Tenant}.</p>
 */
class RemoteCodeVerifierAdapterImplTest {

    private static final String DAG = "{\"id\":\"dag1\",\"tasks\":[]}";

    private HttpServer server;
    private final List<String> paths = new ArrayList<>();
    private final AtomicReference<String> body = new AtomicReference<>();
    private final AtomicReference<String> authorization = new AtomicReference<>();
    private final AtomicReference<String> tenantHeader = new AtomicReference<>();
    private final AtomicInteger status = new AtomicInteger(200);
    private final AtomicReference<String> answer = new AtomicReference<>("[[],[\"pyspark\"]]");

    private RemoteCodeVerifierAdapterImpl adapter;
    private final Tenant tenant = new Tenant();

    @BeforeEach
    void before() throws IOException {
        this.tenant.setId("energie-demo");
        this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        this.server.createContext("/", this::handle);
        this.server.start();

        ObjectMapper objectMapper = JsonMapper.builder().build();
        this.adapter = new RemoteCodeVerifierAdapterImpl(objectMapper);
        this.adapter.setEtlUrl("http://127.0.0.1:" + this.server.getAddress().getPort());
        this.adapter.init();
    }

    @AfterEach
    void after() {
        this.server.stop(0);
    }

    private void handle(HttpExchange exchange) throws IOException {
        this.paths.add(exchange.getRequestURI().toString());
        this.authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
        this.tenantHeader.set(exchange.getRequestHeaders().getFirst("X-Tenant"));
        this.body.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));

        byte[] payload = this.answer.get().getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(this.status.get(), payload.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(payload);
        }
    }

    @Test
    @DisplayName("moteur injoignable : 503 SERVICE_UNAVAILABLE, pas 500 UNKNOWN")
    void anUnreachableEngineIsAServiceUnavailable() throws IOException {
        this.server.stop(0);
        reactor.test.StepVerifier.create(this.adapter.verify(new Tenant(), "etl", "pandas", "{\"id\":\"d\",\"tasks\":[]}"))
                .expectError(graal.systems.core.ServiceUnavailableException.class)
                .verify();
        reactor.test.StepVerifier.create(this.adapter.generate(new Tenant(), "pandas", "{\"id\":\"d\",\"tasks\":[]}"))
                .expectError(graal.systems.core.ServiceUnavailableException.class)
                .verify();
    }

    @Test
    @DisplayName("POST /tasks/actions, JSON, sans Authorization ni X-Tenant")
    void theCallGoesToTasksActionsWithoutAnyCredential() {
        StepVerifier.create(this.adapter.verify(this.tenant, "etl", "pyspark", DAG))
                .expectNext(true)
                .verifyComplete();

        assertThat(this.paths).containsExactly("/tasks/actions");
        assertThat(this.body.get())
                .contains("\"type\":\"verify\"")
                .contains("\"language\":\"pyspark\"")
                .contains("\"dag\":{");
        // Le service est ClusterIP et n'a rien pour verifier un jeton : lui en envoyer un
        // entretiendrait l'illusion d'un controle (ADR 0009).
        assertThat(this.authorization.get()).isNull();
        assertThat(this.tenantHeader.get()).isNull();
        // Le parametre `source` disparait : il ne servait qu'a choisir un interpreteur, et il n'y
        // en avait qu'un.
        assertThat(this.paths.get(0)).doesNotContain("source").doesNotContain("verify&");
    }

    @Test
    @DisplayName("apache_beam est traduit en beam AVANT de partir")
    void apacheBeamIsTranslatedBeforeTheCall() {
        StepVerifier.create(this.adapter.verify(this.tenant, "etl", "apache_beam", DAG))
                .expectNext(true)
                .verifyComplete();

        assertThat(this.body.get()).contains("\"language\":\"beam\"");
    }

    @Test
    @DisplayName("ray est refuse sans AUCUN appel reseau")
    void rayNeverReachesTheService() {
        StepVerifier.create(this.adapter.verify(this.tenant, "etl", "ray", DAG))
                .verifyErrorSatisfies(e -> {
                    assertThat(e).isInstanceOf(InternalException.class);
                    assertThat(((InternalException) e).getError().getErrors().get(0).getField()).isEqualTo("mode");
                });

        assertThat(this.paths).isEmpty();
    }

    @Test
    @DisplayName("un DAG invalide remonte le message du low-code, pas un UNKNOWN")
    void anInvalidDagCarriesTheLowcodeMessage() {
        this.status.set(422);
        this.answer.set("{\"detail\":[{\"msg\":\"Task OrderBy not compatible with Apache_Beam\"}]}");

        StepVerifier.create(this.adapter.verify(this.tenant, "etl", "apache_beam", DAG))
                .verifyErrorSatisfies(e -> assertThat(e)
                        .isInstanceOf(InternalException.class)
                        .hasMessageContaining("Task OrderBy not compatible"));
    }

    @Test
    @DisplayName("un detail en chaine simple (HTTPException FastAPI) remonte aussi")
    void aPlainDetailCarriesToo() {
        this.status.set(400);
        this.answer.set("{\"detail\":\"Error while processing the DAG.\"}");

        StepVerifier.create(this.adapter.verify(this.tenant, "etl", "pandas", DAG))
                .verifyErrorSatisfies(e -> assertThat(e)
                        .isInstanceOf(InternalException.class)
                        .hasMessageContaining("Error while processing the DAG."));
    }

    @Test
    @DisplayName("un DAG qui n'est pas du JSON est refuse avant l'appel")
    void aMalformedDagIsRefusedBeforeTheCall() {
        StepVerifier.create(this.adapter.verify(this.tenant, "etl", "pyspark", "pas du json"))
                .verifyError(InternalException.class);

        assertThat(this.paths).isEmpty();
    }
}
