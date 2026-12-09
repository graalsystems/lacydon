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
 * Le point d'interception du journal, seul : ce qu'il ecrit, ce qu'il n'ecrit pas, et surtout
 * qu'une ligne PERDUE se voit (compteur, log ERROR) sans jamais faire echouer la requete.
 */
class AuditActionWebFilterTest {

    /** Un port qui garde ce qu'on lui donne, ou qui echoue. */
    static final class Port implements AuditActionManagerInputPort {
        final List<AuditAction> recorded = new CopyOnWriteArrayList<>();
        final boolean fail;
        /** Echecs transitoires a rendre avant de reussir. */
        final java.util.concurrent.atomic.AtomicInteger failuresLeft = new java.util.concurrent.atomic.AtomicInteger();
        /** Delai de l'insertion (une base lente). */
        java.time.Duration delay = java.time.Duration.ZERO;

        Port(boolean fail) {
            this.fail = fail;
        }

        @Override
        public Mono<Void> record(AuditAction action) {
            if (this.fail) {
                return Mono.error(new IllegalStateException("base indisponible"));
            }
            if (this.failuresLeft.getAndDecrement() > 0) {
                return Mono.error(new IllegalStateException("pool epuise"));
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
        Jwt jwt = Jwt.withTokenValue("jeton-qui-ne-doit-jamais-sortir").header("alg", "RS256")
                .subject("service-account-agent-mcp").claim("azp", "agent-mcp").build();
        return new InternalAuthentication("locataire-a", AuthenticationType.CLIENT, null, jwt, List.of(), false, null);
    }

    /** Joue la requete : la chaine rend {@code status} (ou echoue), puis la reponse part. */
    private static void play(AuditActionWebFilter filter, MockServerWebExchange exchange, InternalAuthentication who,
                             WebFilterChain chain, HttpStatus onError) {
        Mono<Void> run = filter.filter(exchange, chain)
                // Le gestionnaire d'erreurs de WebFlux ecrit la reponse HORS de la chaine des filtres.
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
    @DisplayName("une ecriture : une ligne CLIENT, sans jeton, IP de X-Real-IP et pas de X-Forwarded-For")
    void aWriteIsRecorded() {
        Port port = new Port(false);
        AuditActionWebFilter filter = filter(port, true, new SimpleMeterRegistry());
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest
                .post("/api/v1/projects/p-1/jobs?secret=ne-pas-garder")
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
        assertThat(line.toString()).doesNotContain("jeton-qui-ne-doit-jamais-sortir").doesNotContain("ne-pas-garder")
                .doesNotContain("6.6.6.6");
        assertThat(filter.recordedCount()).isEqualTo(1);
        assertThat(filter.lostCount()).isZero();
    }

    @Test
    @DisplayName("request_id : l'identifiant de la requête (traceId posé par RequestIdWebFilter), jamais le X-Request-ID de l'appelant")
    void theRequestIdIsNeverTheCallersHeader() {
        Port port = new Port(false);
        AuditActionWebFilter filter = filter(port, true, new SimpleMeterRegistry());
        MockServerWebExchange forged = MockServerWebExchange.from(MockServerHttpRequest
                .post("/api/v1/projects/p-1/jobs").header("X-Request-ID", "forge-une-autre-requete"));
        play(filter, forged, agent(), status(HttpStatus.CREATED), null);
        // Sans trace active : l'identifiant de requête du serveur.
        assertThat(port.recorded.getFirst().requestId()).isEqualTo(forged.getRequest().getId()).isNotEqualTo("forge-une-autre-requete");

        MockServerWebExchange traced = MockServerWebExchange.from(MockServerHttpRequest
                .post("/api/v1/projects/p-1/jobs").header("X-Request-ID", "forge-une-autre-requete"));
        traced.getAttributes().put(graal.systems.app.telemetry.RequestIdWebFilter.ATTRIBUTE, "4bf92f3577b34da6a3ce929d0e0e4736");
        play(filter, traced, agent(), status(HttpStatus.CREATED), null);
        assertThat(port.recorded.get(1).requestId()).isEqualTo("4bf92f3577b34da6a3ce929d0e0e4736");
    }

    @Test
    @DisplayName("une ecriture qui ne s'enregistre pas : la requete reussit, la perte est comptee")
    void aLostLineIsCountedNotSilent() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        AuditActionWebFilter filter = filter(new Port(true), true, registry);
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.patch("/api/v1/jobs/j-1"));
        play(filter, exchange, agent(), status(HttpStatus.OK), null);

        assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(filter.lostCount()).isEqualTo(1);
        assertThat(registry.get("graal.audit.actions").tag("outcome", "lost").counter().count()).isEqualTo(1.0);
    }

    @Test
    @DisplayName("la reponse ATTEND sa ligne : quand elle est partie, la ligne est en base (base lente)")
    void theResponseWaitsForItsLine() {
        Port port = new Port(false);
        port.delay = java.time.Duration.ofMillis(300);
        AuditActionWebFilter filter = filter(port, true, new SimpleMeterRegistry());
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.delete("/api/v1/jobs/j-1"));
        play(filter, exchange, agent(), status(HttpStatus.ACCEPTED), null);
        // play() rend la main quand la reponse est complete : la ligne y est deja, sans attente.
        assertThat(port.recorded).hasSize(1);
        assertThat(filter.lostCount()).isZero();
    }

    @Test
    @DisplayName("une erreur transitoire est retentee : la ligne est ecrite, rien n'est perdu")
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
    @DisplayName("sous charge : 500 requetes concurrentes sur une base lente, 500 lignes, aucune perte")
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
    @DisplayName("lectures : une lecture autorisee est ecrite (READ), sauf si graal.audit.reads.enabled=false")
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
        assertThat(off.recorded).as("lectures coupees").isEmpty();
    }

    @Test
    @DisplayName("un refus RBAC sur une LECTURE est ecrit meme lectures coupees ; un anonyme ne l'est pas")
    void refusalsAndReads() {
        Port port = new Port(false);
        AuditActionWebFilter filter = filter(port, false, new SimpleMeterRegistry());

        play(filter, MockServerWebExchange.from(MockServerHttpRequest.get("/api/v1/projects/p-1")), agent(),
                status(HttpStatus.OK), null);
        assertThat(port.recorded).as("lecture autorisee, lectures coupees").isEmpty();

        play(filter, MockServerWebExchange.from(MockServerHttpRequest.post("/api/v1/tickets")), null,
                status(HttpStatus.CREATED), null);
        assertThat(port.recorded).as("anonyme").isEmpty();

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
    @DisplayName("POST /client-errors : telemetrie de la console, aucune ligne d'audit, meme refusee")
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
    @DisplayName("hors /api/v1 : rien")
    void outsideTheApi() {
        Port port = new Port(false);
        AuditActionWebFilter filter = filter(port, true, new SimpleMeterRegistry());
        play(filter, MockServerWebExchange.from(MockServerHttpRequest.post("/actuator/refresh")), agent(),
                status(HttpStatus.OK), null);
        assertThat(port.recorded).isEmpty();
    }
}
