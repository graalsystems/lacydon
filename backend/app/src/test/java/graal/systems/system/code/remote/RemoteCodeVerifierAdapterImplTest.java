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
 * The call to the low-code service — {@code docs/handoff/J2.md} §2ter, item 1, and
 * {@code docs/adr/0009-lowcode-stateless-service.md}.
 *
 * <p>A real HTTP server (the JDK's, no added dependency) on a real port: it is the
 * only way to prove what goes over the wire — the route, the body, and above all
 * <strong>the absence</strong> of the {@code Authorization} and {@code X-Tenant} headers.</p>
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
    @DisplayName("unreachable engine: 503 SERVICE_UNAVAILABLE, not 500 UNKNOWN")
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
    @DisplayName("POST /tasks/actions, JSON, without Authorization or X-Tenant")
    void theCallGoesToTasksActionsWithoutAnyCredential() {
        StepVerifier.create(this.adapter.verify(this.tenant, "etl", "pyspark", DAG))
                .expectNext(true)
                .verifyComplete();

        assertThat(this.paths).containsExactly("/tasks/actions");
        assertThat(this.body.get())
                .contains("\"type\":\"verify\"")
                .contains("\"language\":\"pyspark\"")
                .contains("\"dag\":{");
        // The service is ClusterIP and has nothing to verify a token: sending it one
        // would maintain the illusion of a check (ADR 0009).
        assertThat(this.authorization.get()).isNull();
        assertThat(this.tenantHeader.get()).isNull();
        // The `source` parameter goes away: it only served to choose an interpreter, and there was
        // only one.
        assertThat(this.paths.get(0)).doesNotContain("source").doesNotContain("verify&");
    }

    @Test
    @DisplayName("apache_beam is translated to beam BEFORE leaving")
    void apacheBeamIsTranslatedBeforeTheCall() {
        StepVerifier.create(this.adapter.verify(this.tenant, "etl", "apache_beam", DAG))
                .expectNext(true)
                .verifyComplete();

        assertThat(this.body.get()).contains("\"language\":\"beam\"");
    }

    @Test
    @DisplayName("ray is refused without ANY network call")
    void rayNeverReachesTheService() {
        StepVerifier.create(this.adapter.verify(this.tenant, "etl", "ray", DAG))
                .verifyErrorSatisfies(e -> {
                    assertThat(e).isInstanceOf(InternalException.class);
                    assertThat(((InternalException) e).getError().getErrors().get(0).getField()).isEqualTo("mode");
                });

        assertThat(this.paths).isEmpty();
    }

    @Test
    @DisplayName("an invalid DAG passes on the low-code message, not an UNKNOWN")
    void anInvalidDagCarriesTheLowcodeMessage() {
        this.status.set(422);
        this.answer.set("{\"detail\":[{\"msg\":\"Task OrderBy not compatible with Apache_Beam\"}]}");

        StepVerifier.create(this.adapter.verify(this.tenant, "etl", "apache_beam", DAG))
                .verifyErrorSatisfies(e -> assertThat(e)
                        .isInstanceOf(InternalException.class)
                        .hasMessageContaining("Task OrderBy not compatible"));
    }

    @Test
    @DisplayName("a detail as a plain string (FastAPI HTTPException) is passed on too")
    void aPlainDetailCarriesToo() {
        this.status.set(400);
        this.answer.set("{\"detail\":\"Error while processing the DAG.\"}");

        StepVerifier.create(this.adapter.verify(this.tenant, "etl", "pandas", DAG))
                .verifyErrorSatisfies(e -> assertThat(e)
                        .isInstanceOf(InternalException.class)
                        .hasMessageContaining("Error while processing the DAG."));
    }

    @Test
    @DisplayName("a DAG that is not JSON is refused before the call")
    void aMalformedDagIsRefusedBeforeTheCall() {
        StepVerifier.create(this.adapter.verify(this.tenant, "etl", "pyspark", "not json"))
                .verifyError(InternalException.class);

        assertThat(this.paths).isEmpty();
    }
}
