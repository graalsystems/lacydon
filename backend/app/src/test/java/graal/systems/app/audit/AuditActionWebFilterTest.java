package graal.systems.app.audit;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.AuthenticationType;
import graal.systems.core.InternalAuthentication;
import graal.systems.core.SharedErrorCodes;
import graal.systems.core.Tenant;
import graal.systems.iam.AuditAction;
import graal.systems.iam.AuditActionPage;
import graal.systems.iam.AuditActionQuery;
import graal.systems.iam.port.AuditActionManagerInputPort;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The interception point of the log, alone: what it writes, what it does not write, and above all
 * that a LOST row is visible (counter, ERROR log) without ever making the request fail.
 */
class AuditActionWebFilterTest {

    /** A port that keeps what it is given, or that fails. */
    static final class Port implements AuditActionManagerInputPort {
        final List<AuditAction> recorded = new CopyOnWriteArrayList<>();
        final boolean fail;
        /** Transient failures to return before succeeding. */
        final java.util.concurrent.atomic.AtomicInteger failuresLeft = new java.util.concurrent.atomic.AtomicInteger();
        /** Insertion delay (a slow database). */
        java.time.Duration delay = java.time.Duration.ZERO;

        Port(boolean fail) {
            this.fail = fail;
        }

        @Override
        public Mono<Void> record(AuditAction action) {
            if (this.fail) {
                return Mono.error(new IllegalStateException("base unavailable"));
            }
            if (this.failuresLeft.getAndDecrement() > 0) {
                return Mono.error(new IllegalStateException("pool exhausted"));
            }
            return Mono.delay(this.delay).then(Mono.fromRunnable(() -> this.recorded.add(action)));
        }

        @Override
        public Mono<reactor.core.publisher.Flux<AuditAction>> exportAuditActions(Tenant tenant, AuditActionQuery query) {
            return Mono.empty();
        }

        @Override
        public Mono<AuditActionPage> findAuditActions(Tenant tenant, AuditActionQuery query) {
            return Mono.empty();
        }
    }

    private static AuditActionWebFilter filter(Port port, boolean reads, SimpleMeterRegistry registry) {
        DefaultListableBeanFactory beans = new DefaultListableBeanFactory();
        beans.registerSingleton("port", port);
        beans.registerSingleton("meters", registry);
        return new AuditActionWebFilter(beans.getBeanProvider(AuditActionManagerInputPort.class), Instant::now,
                beans.getBeanProvider(MeterRegistry.class), true, reads);
    }

    private static InternalAuthentication agent() {
        Jwt jwt = Jwt.withTokenValue("token-that-must-not-leak").header("alg", "RS256")
                .subject("service-account-agent-mcp").claim("azp", "agent-mcp").build();
        return new InternalAuthentication("tenant-a", AuthenticationType.CLIENT, null, jwt, List.of(), false, null);
    }

    /** Plays the request: the chain returns {@code status} (or fails), then the response leaves. */
    private static void play(AuditActionWebFilter filter, MockServerWebExchange exchange, InternalAuthentication who,
                             WebFilterChain chain, HttpStatus onError) {
        Mono<Void> run = filter.filter(exchange, chain)
                // The WebFlux error handler writes the response OUTSIDE the filter chain.
                .onErrorResume(error -> {
                    exchange.getResponse().setStatusCode(onError);
                    return Mono.empty();
                })
                .then(Mono.defer(() -> exchange.getResponse().setComplete()));
        if (who != null) {
            run = run.contextWrite(ReactiveSecurityContextHolder.withAuthentication(who));
        }
        run.block();
    }

    private static WebFilterChain status(HttpStatus status) {
        return exchange -> {
            exchange.getResponse().setStatusCode(status);
            return Mono.empty();
        };
    }

    @Test
    @DisplayName("a write: a CLIENT entry, without a token, IP from X-Real-IP and not from X-Forwarded-For")
    void aWriteIsRecorded() {
        Port port = new Port(false);
        AuditActionWebFilter filter = filter(port, true, new SimpleMeterRegistry());
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest
                .post("/api/v1/projects/p-1/jobs?secret=do-not-keep")
                .header("X-Real-IP", "198.51.100.4")
                .header("X-Forwarded-For", "6.6.6.6, 198.51.100.4"));
        play(filter, exchange, agent(), status(HttpStatus.CREATED), null);

        assertThat(port.recorded).hasSize(1);
        AuditAction line = port.recorded.getFirst();
        assertThat(line.principalType()).isEqualTo("CLIENT");
        assertThat(line.principalId()).isEqualTo("agent-mcp");
        assertThat(line.azp()).isEqualTo("agent-mcp");
        assertThat(line.action()).isEqualTo("/job/create");
        assertThat(line.projectId()).isEqualTo("p-1");
        assertThat(line.result()).isEqualTo(AuditAction.ALLOWED);
        assertThat(line.httpStatus()).isEqualTo(201);
        assertThat(line.path()).isEqualTo("/api/v1/projects/p-1/jobs");
        assertThat(line.ip()).isEqualTo("198.51.100.4");
        assertThat(line.actor()).isEqualTo(AuditAction.AGENT);
        assertThat(line.kind()).isEqualTo(AuditAction.WRITE);
        assertThat(line.toString()).doesNotContain("token-that-must-not-leak").doesNotContain("do-not-keep")
                .doesNotContain("6.6.6.6");
        assertThat(filter.recordedCount()).isEqualTo(1);
        assertThat(filter.lostCount()).isZero();
    }

    @Test
    @DisplayName("request_id: the identifier of the request (traceId set by RequestIdWebFilter), never the caller's X-Request-ID")
    void theRequestIdIsNeverTheCallersHeader() {
        Port port = new Port(false);
        AuditActionWebFilter filter = filter(port, true, new SimpleMeterRegistry());
        MockServerWebExchange forged = MockServerWebExchange.from(MockServerHttpRequest
                .post("/api/v1/projects/p-1/jobs").header("X-Request-ID", "forged-from-another-request"));
        play(filter, forged, agent(), status(HttpStatus.CREATED), null);
        // Without an active trace: the server's request identifier.
        assertThat(port.recorded.getFirst().requestId()).isEqualTo(forged.getRequest().getId()).isNotEqualTo("forged-from-another-request");

        MockServerWebExchange traced = MockServerWebExchange.from(MockServerHttpRequest
                .post("/api/v1/projects/p-1/jobs").header("X-Request-ID", "forged-from-another-request"));
        traced.getAttributes().put(graal.systems.app.telemetry.RequestIdWebFilter.ATTRIBUTE, "4bf92f3577b34da6a3ce929d0e0e4736");
        play(filter, traced, agent(), status(HttpStatus.CREATED), null);
        assertThat(port.recorded.get(1).requestId()).isEqualTo("4bf92f3577b34da6a3ce929d0e0e4736");
    }

    @Test
    @DisplayName("a write that does not get recorded: the request succeeds, the loss is counted")
    void aLostLineIsCountedNotSilent() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        AuditActionWebFilter filter = filter(new Port(true), true, registry);
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.patch("/api/v1/jobs/j-1"));
        play(filter, exchange, agent(), status(HttpStatus.OK), null);

        assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(filter.lostCount()).isEqualTo(1);
        assertThat(registry.get("graal.audit.actions").tag("outcome", "lost").counter().count()).isEqualTo(1.0);
    }

    /** The person of a personal token, as its owner is given to the rest of graal-api. */
    private static InternalAuthentication holder() {
        graal.systems.core.User user = new graal.systems.core.User();
        user.setId("local-1");
        user.setUsername("alice");
        Jwt jwt = Jwt.withTokenValue("graal-personal-token").header("alg", "none").subject("alice-id").claim("azp", "personal-token:tk-1").build();
        return new InternalAuthentication("tenant-a", AuthenticationType.USER, user, jwt, List.of(), false, null);
    }

    @Test
    @DisplayName("a query of the SQL endpoint: a READ by its person, on its data warehouse, under the engine's name for it")
    void aQueryOfTheLakeIsRecorded() {
        Port port = new Port(false);
        port.delay = java.time.Duration.ofMillis(300);
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest
                .post("https://sql.example.org/v1/statement").header("X-Real-IP", "198.51.100.4")
                .header("Authorization", "Basic do-not-keep").body("select 'do-not-keep'"));
        filter(port, true, new SimpleMeterRegistry()).lakeQuery(exchange, holder(), "dwh-1", "20261225_101010_00001_abcde").block();

        // Awaited: when the answer leaves, the line is in the database.
        assertThat(port.recorded).hasSize(1);
        AuditAction line = port.recorded.getFirst();
        assertThat(line.tenantId()).isEqualTo("tenant-a");
        assertThat(line.principalType()).isEqualTo("USER");
        assertThat(line.principalId()).as("the id the console's actions carry").isEqualTo("local-1");
        assertThat(line.principalName()).isEqualTo("alice");
        assertThat(line.azp()).as("through which personal token").isEqualTo("personal-token:tk-1");
        assertThat(line.actor()).isEqualTo(AuditAction.HUMAN);
        assertThat(line.action()).as("as the console's queries").isEqualTo("/query/create");
        assertThat(line.kind()).isEqualTo(AuditAction.READ);
        assertThat(line.resourceType()).isEqualTo("datawarehouse");
        assertThat(line.resourceId()).isEqualTo("dwh-1");
        assertThat(line.externalRef()).isEqualTo("20261225_101010_00001_abcde");
        assertThat(line.path()).isEqualTo("/v1/statement");
        assertThat(line.ip()).isEqualTo("198.51.100.4");
        assertThat(line.result()).isEqualTo(AuditAction.ALLOWED);
        assertThat(line.toString()).doesNotContain("do-not-keep");
    }

    @Test
    @DisplayName("a query of the SQL endpoint: no line when reads are not logged, and a lost line does not fail the query")
    void aQueryOfTheLakeIsARead() {
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.post("https://sql.example.org/v1/statement"));
        Port port = new Port(false);
        filter(port, false, new SimpleMeterRegistry()).lakeQuery(exchange, holder(), "dwh-1", "q-1").block();
        assertThat(port.recorded).isEmpty();

        AuditActionWebFilter unavailable = filter(new Port(true), true, new SimpleMeterRegistry());
        unavailable.lakeQuery(exchange, holder(), "dwh-1", "q-1").block();
        assertThat(unavailable.lostCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("the response WAITS for its entry: when it has left, the entry is in the database (slow database)")
    void theResponseWaitsForItsLine() {
        Port port = new Port(false);
        port.delay = java.time.Duration.ofMillis(300);
        AuditActionWebFilter filter = filter(port, true, new SimpleMeterRegistry());
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.delete("/api/v1/jobs/j-1"));
        play(filter, exchange, agent(), status(HttpStatus.ACCEPTED), null);
        // play() returns when the response is complete: the row is already there, without waiting.
        assertThat(port.recorded).hasSize(1);
        assertThat(filter.lostCount()).isZero();
    }

    @Test
    @DisplayName("a transient error is retried: the entry is written, nothing is lost")
    void transientFailuresAreRetried() {
        Port port = new Port(false);
        port.failuresLeft.set(2);
        AuditActionWebFilter filter = filter(port, true, new SimpleMeterRegistry());
        play(filter, MockServerWebExchange.from(MockServerHttpRequest.post("/api/v1/projects")), agent(),
                status(HttpStatus.CREATED), null);
        assertThat(port.recorded).hasSize(1);
        assertThat(filter.lostCount()).isZero();
        assertThat(filter.recordedCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("under load: 500 concurrent requests on a slow database, 500 entries, no loss")
    void noLossUnderLoad() {
        Port port = new Port(false);
        port.delay = java.time.Duration.ofMillis(20);
        AuditActionWebFilter filter = filter(port, true, new SimpleMeterRegistry());
        reactor.core.publisher.Flux.range(0, 500)
                .flatMap(i -> Mono.fromRunnable(() -> play(filter,
                                MockServerWebExchange.from(MockServerHttpRequest.patch("/api/v1/jobs/j-" + i)), agent(),
                                status(HttpStatus.OK), null))
                        .subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic()), 64)
                .blockLast();
        assertThat(port.recorded).hasSize(500);
        assertThat(filter.lostCount()).isZero();
    }

    @Test
    @DisplayName("reads: an authorized read is written (READ), unless graal.audit.reads.enabled=false")
    void allowedReadsAreJournaled() {
        Port port = new Port(false);
        play(filter(port, true, new SimpleMeterRegistry()), MockServerWebExchange.from(MockServerHttpRequest.get("/api/v1/projects/p-1")),
                agent(), status(HttpStatus.OK), null);
        assertThat(port.recorded).hasSize(1);
        assertThat(port.recorded.getFirst().kind()).isEqualTo(AuditAction.READ);
        assertThat(port.recorded.getFirst().result()).isEqualTo(AuditAction.ALLOWED);
        assertThat(port.recorded.getFirst().action()).isEqualTo("/project/read");

        Port off = new Port(false);
        play(filter(off, false, new SimpleMeterRegistry()), MockServerWebExchange.from(MockServerHttpRequest.get("/api/v1/projects/p-1")),
                agent(), status(HttpStatus.OK), null);
        assertThat(off.recorded).as("reads coupees").isEmpty();
    }

    @Test
    @DisplayName("an RBAC refusal on a READ is written even with reads disabled; an anonymous one is not")
    void refusalsAndReads() {
        Port port = new Port(false);
        AuditActionWebFilter filter = filter(port, false, new SimpleMeterRegistry());

        play(filter, MockServerWebExchange.from(MockServerHttpRequest.get("/api/v1/projects/p-1")), agent(),
                status(HttpStatus.OK), null);
        assertThat(port.recorded).as("read allowed, reads cut off").isEmpty();

        play(filter, MockServerWebExchange.from(MockServerHttpRequest.post("/api/v1/tickets")), null,
                status(HttpStatus.CREATED), null);
        assertThat(port.recorded).as("anonymous").isEmpty();

        WebFilterChain refused = exchange -> Mono.error(SharedErrorCodes.G_UNAUTHORIZED.wrapAsException());
        play(filter, MockServerWebExchange.from(MockServerHttpRequest.get("/api/v1/projects/p-1")), agent(),
                refused, HttpStatus.FORBIDDEN);
        assertThat(port.recorded).hasSize(1);
        AuditAction line = port.recorded.getFirst();
        assertThat(line.result()).isEqualTo(AuditAction.DENIED);
        assertThat(line.httpStatus()).isEqualTo(403);
        assertThat(line.action()).isEqualTo("/project/read");
        assertThat(line.method()).isEqualTo("GET");
    }

    @Test
    @DisplayName("POST /client-errors: console telemetry, no audit entry, even when refused")
    void clientErrorsAreNotJournaled() {
        Port port = new Port(false);
        AuditActionWebFilter filter = filter(port, true, new SimpleMeterRegistry());
        play(filter, MockServerWebExchange.from(MockServerHttpRequest.post("/api/v1/client-errors")), agent(),
                status(HttpStatus.ACCEPTED), null);
        play(filter, MockServerWebExchange.from(MockServerHttpRequest.post("/api/v1/client-errors")), agent(),
                status(HttpStatus.TOO_MANY_REQUESTS), null);
        assertThat(port.recorded).isEmpty();
    }

    @Test
    @DisplayName("outside /api/v1: nothing")
    void outsideTheApi() {
        Port port = new Port(false);
        AuditActionWebFilter filter = filter(port, true, new SimpleMeterRegistry());
        play(filter, MockServerWebExchange.from(MockServerHttpRequest.post("/actuator/refresh")), agent(),
                status(HttpStatus.OK), null);
        assertThat(port.recorded).isEmpty();
    }

    @Test
    @DisplayName("every refusal of rights is DENIED, whatever its code and status; a broken query is not")
    void refusalsByWhatTheyAre() {
        graal.systems.core.Error error = new graal.systems.core.Error();
        error.setCode("SOME_CODE");
        for (RuntimeException refusal : List.of(new graal.systems.core.ForbiddenException(error),
                new graal.systems.core.RefusedException(error))) {
            Port port = new Port(false);
            MockServerWebExchange exchange = MockServerWebExchange.from(
                    MockServerHttpRequest.post("/api/v1/datawarehouses/d1/queries"));
            play(filter(port, false, new SimpleMeterRegistry()), exchange, agent(), e -> Mono.error(refusal), HttpStatus.BAD_REQUEST);
            assertThat(port.recorded).singleElement().satisfies(line -> {
                assertThat(line.result()).as(refusal.getClass().getSimpleName()).isEqualTo(AuditAction.DENIED);
                assertThat(line.httpStatus()).isEqualTo(400);
            });
        }
        Port port = new Port(false);
        play(filter(port, false, new SimpleMeterRegistry()),
                MockServerWebExchange.from(MockServerHttpRequest.post("/api/v1/datawarehouses/d1/queries")), agent(),
                e -> Mono.error(new graal.systems.core.InternalException(error)), HttpStatus.BAD_REQUEST);
        assertThat(port.recorded).singleElement().satisfies(line -> assertThat(line.result()).isEqualTo(AuditAction.ALLOWED));
    }

    @Test
    @DisplayName("a 403 that a handler answers itself is a refusal, on a read too when reads are not logged")
    void refusalAnsweredByTheHandler() {
        for (MockServerHttpRequest request : List.of(MockServerHttpRequest.post("/api/v1/agents/a1/runs").build(),
                MockServerHttpRequest.get("/api/v1/agents/a1").build())) {
            Port port = new Port(false);
            play(filter(port, false, new SimpleMeterRegistry()), MockServerWebExchange.from(request), agent(),
                    status(HttpStatus.FORBIDDEN), HttpStatus.INTERNAL_SERVER_ERROR);
            assertThat(port.recorded).as(request.getMethod().name()).singleElement().satisfies(line -> {
                assertThat(line.result()).isEqualTo(AuditAction.DENIED);
                assertThat(line.httpStatus()).isEqualTo(403);
            });
        }
    }

    @Test
    @DisplayName("a refusal of the SQL endpoint is written whether reads are logged or not; a query taken is not")
    void endpointRefusals() {
        Port port = new Port(false);
        AuditActionWebFilter filter = filter(port, false, new SimpleMeterRegistry());
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.post("/v1/statement"));
        filter.lakeQuery(exchange, agent(), "dwh-1", "q1").block();
        assertThat(port.recorded).isEmpty();
        filter.lakeQueryRefused(exchange, agent(), "dwh-1", "q1").block();
        assertThat(port.recorded).singleElement().satisfies(line -> {
            assertThat(line.result()).isEqualTo(AuditAction.DENIED);
            assertThat(line.httpStatus()).isEqualTo(403);
            assertThat(line.action()).isEqualTo("/query/create");
            assertThat(line.resourceType()).isEqualTo("datawarehouse");
            assertThat(line.resourceId()).isEqualTo("dwh-1");
            assertThat(line.externalRef()).isEqualTo("q1");
            assertThat(line.kind()).isEqualTo(AuditAction.READ);
        });
    }
}
