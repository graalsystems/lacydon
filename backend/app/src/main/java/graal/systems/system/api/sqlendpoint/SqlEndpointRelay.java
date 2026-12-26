package graal.systems.system.api.sqlendpoint;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.InternalAuthentication;
import graal.systems.core.Tenant;
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.RbacService;
import graal.systems.system.DataWarehouse;
import graal.systems.system.LakeSession;
import graal.systems.system.StatementTokens;
import graal.systems.system.adapter.DataWarehouseRepositoryAdapter;
import graal.systems.system.adapter.EngineWriterCredentialsAdapter;
import graal.systems.system.adapter.SqlEndpointAuthenticator.Caller;
import graal.systems.system.adapter.SqlEndpointJournal;
import graal.systems.system.adapter.SqlEndpointQueryRepositoryAdapter;
import graal.systems.system.adapter.SqlEndpointQueryRepositoryAdapter.Running;
import graal.systems.system.port.DataWarehouseManagerInputPort;
import graal.systems.system.port.LakeAccessInputPort;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Relays a statement and its pages to the engine of the caller's organization, under the caller's own name (ADR 0139).
 * A client chooses neither: the organization and the person come from its password, the session user from them, the
 * engine from them, and a page is served only to the person whose statement it belongs to.
 */
@Slf4j
class SqlEndpointRelay {

    /** The first answer of the engine only says the statement is queued. */
    private static final int MAX_FIRST_ANSWER = 4 * 1024 * 1024;
    /** The name of the engine's error for a right that is missing, which this endpoint uses as well. */
    private static final String PERMISSION_DENIED = "PERMISSION_DENIED";
    /** A client whose connection breaks while it reads the last page asks for it again: this long, it is served. */
    static final Duration LAST_PAGE_KEPT = Duration.ofMinutes(1);
    /** An engine asked to stop a query has stopped it long before: nobody waits longer to know. */
    private static final Duration STOP_PATIENCE = Duration.ofSeconds(5);

    /** A failure the client is told as that of its query, in words meant for it. */
    static final class Failed extends RuntimeException {
        private final String errorName;

        Failed(String errorName, String message) {
            super(message, null, false, false);
            this.errorName = errorName;
        }

        static Failed engine(String message) {
            return new Failed("REMOTE_HOST_GONE", message);
        }

        String errorName() {
            return this.errorName;
        }
    }

    /** What an engine of an organization is reached with. */
    private record Engine(DataWarehouse warehouse, SqlEngineAddresses.Address address, List<String> passwords) {
    }

    /** What a request carries, read and accepted. */
    private record Accepted(BiSqlClassifier.Asked asked, Map<String, String> prepared) {
    }

    /** The first answer of the engine, whole: it names the query. */
    private record First(Running running, HttpHeaders headers, byte[] head, byte[] tail, String errorName,
                         boolean refused) {
    }

    private final SqlEndpointSettings settings;
    private final DataWarehouseManagerInputPort warehouses;
    private final DataWarehouseRepositoryAdapter repository;
    private final EngineWriterCredentialsAdapter credentials;
    private final RbacService rbac;
    private final SqlEndpointQueryRepositoryAdapter queries;
    private final SqlEndpointJournal journal;
    private final SqlEngineAddresses addresses;
    private final EngineClient engines;
    private final NamedTables tables;
    private final InstantSource clock;
    private final StatementReaders readers = new StatementReaders();

    SqlEndpointRelay(SqlEndpointSettings settings, DataWarehouseManagerInputPort warehouses, DataWarehouseRepositoryAdapter repository,
                     EngineWriterCredentialsAdapter credentials, RbacService rbac, SqlEndpointQueryRepositoryAdapter queries,
                     SqlEndpointJournal journal, SqlEngineAddresses addresses, EngineClient engines, LakeAccessInputPort lake,
                     InstantSource clock) {
        this.settings = settings;
        this.warehouses = warehouses;
        this.repository = repository;
        this.credentials = credentials;
        this.rbac = rbac;
        this.queries = queries;
        this.journal = journal;
        this.addresses = addresses;
        this.engines = engines;
        this.tables = new NamedTables(lake);
        this.clock = clock;
    }

    // ── A statement ────────────────────────────────────────────────────────────────────────────

    Mono<Void> statement(ServerWebExchange exchange, Caller caller, String sql) {
        HttpHeaders client = exchange.getRequest().getHeaders();
        // Its length before it waits for its turn: what waits is held.
        return Mono.fromRunnable(() -> BiSqlClassifier.checkLength(sql)).then(this.readers.read(caller, () -> {
                    Map<String, String> prepared = TrinoHeaders.prepared(client);
                    return new Accepted(BiSqlClassifier.classify(sql, prepared, StatementTokens.LONGEST), prepared);
                }))
                .flatMap(accepted -> sessionOf(caller, accepted.asked().kind()).flatMap(session -> {
                    HttpHeaders headers = TrinoHeaders.toEngine(client, accepted.prepared(), session.user(),
                            properties(accepted.asked().kind()));
                    return engineOf(caller).flatMap(engine -> mayName(caller, session, accepted.asked().tables(), headers)
                            .flatMap(may -> may ? start(exchange, caller, engine, headers, sql)
                                    : refused(exchange, caller, engine)));
                }))
                .onErrorResume(BiSqlClassifier.Refused.class, e -> {
                    log.info("SQL endpoint: statement of user {} (organization {}) refused", caller.userId(), caller.tenant().getId());
                    return failed(exchange, "NOT_SUPPORTED", e.getMessage());
                })
                .onErrorResume(Failed.class, e -> {
                    String queryId = ownQueryId();
                    // Refused before any data warehouse was asked: the line carries the name this answer gives the query.
                    Mono<Void> line = PERMISSION_DENIED.equals(e.errorName())
                            ? refusal(exchange, caller, null, queryId) : Mono.empty();
                    return line.then(failed(exchange, queryId, e.errorName(), e.getMessage()));
                });
    }

    private Mono<Boolean> mayName(Caller caller, LakeSession session, List<List<String>> names, HttpHeaders toEngine) {
        return this.tables.readable(caller.tenant(), session, names, toEngine)
                .onErrorMap(e -> {
                    log.warn("SQL endpoint: what user {} may read is not known: {}", caller.userId(), e.toString());
                    return new Failed("GENERIC_INTERNAL_ERROR", "the access rules did not answer: retry");
                });
    }

    /** A table they may not read and one that is not there: the engine sees neither, and both have this answer. */
    private Mono<Void> refused(ServerWebExchange exchange, Caller caller, Engine engine) {
        String queryId = ownQueryId();
        return refusal(exchange, caller, engine.warehouse().getId(), queryId)
                .then(failed(exchange, queryId, PERMISSION_DENIED, TrinoMessages.DENIED));
    }

    private String properties(BiSqlClassifier.Kind kind) {
        String limit = "query_max_run_time=" + this.settings.maxDuration().toSeconds() + "s";
        // A plan shows what the engine deduced from the statistics, which count and bound the hidden rows too.
        return kind == BiSqlClassifier.Kind.PLAN ? limit + "," + LakeSession.PLAN_STATISTICS + "=false" : limit;
    }

    /** The session the engine repeats in each of its questions: the same reader as in the console (ADR 0133). */
    private Mono<LakeSession> sessionOf(Caller caller, BiSqlClassifier.Kind kind) {
        Mono<LakeSession> refused = Mono.error(new Failed(PERMISSION_DENIED, "this account cannot read the lake here"));
        if (!(caller.authentication() instanceof InternalAuthentication authentication)
                || !caller.tenant().getId().equals(authentication.getTenantId())) {
            return refused;
        }
        return as(caller, this.rbac.callerIdentity())
                .flatMap(identity -> {
                    LakeSession.Principal principal = identity.administrator() ? LakeSession.Principal.ADMIN
                            : !identity.platform() && "user".equals(identity.type()) ? LakeSession.Principal.USER : null;
                    if (principal == null || !caller.userId().equals(identity.id())) {
                        return refused;
                    }
                    try {
                        return Mono.just(new LakeSession(kind == BiSqlClassifier.Kind.PLAN ? LakeSession.Use.PLAN : LakeSession.Use.READ,
                                principal, identity.id()));
                    } catch (IllegalArgumentException e) {
                        return refused;
                    }
                })
                .switchIfEmpty(refused);
    }

    private static <T> Mono<T> as(Caller caller, Mono<T> work) {
        return work.contextWrite(ReactiveSecurityContextHolder.withAuthentication(caller.authentication()));
    }

    /** The engine the console's SQL editor would use for this person, if it asks graal-api before each read. */
    private Mono<Engine> engineOf(Caller caller) {
        return as(caller, this.warehouses.findTenantTrino(caller.tenant()))
                .switchIfEmpty(Mono.error(Failed.engine("no data warehouse with a dedicated SQL engine is running for you: "
                        + "start one in the console")))
                .flatMap(warehouse -> {
                    // Without its questions, only the engine's file rules would apply: everything, to everybody.
                    if (!warehouse.isEngineDecisions()) {
                        return Mono.error(Failed.engine("the engine of this data warehouse does not ask graal for its "
                                + "access decisions: restart it, or create it again if it has never read the lake"));
                    }
                    return engine(caller.tenant(), warehouse);
                });
    }

    private Mono<Engine> engine(Tenant tenant, DataWarehouse warehouse) {
        SqlEngineAddresses.Address address;
        try {
            address = this.addresses.of(warehouse);
        } catch (RuntimeException e) {
            log.warn("SQL endpoint: data warehouse {} cannot be reached: {}", warehouse.getId(), e.toString());
            return Mono.error(Failed.engine("this data warehouse cannot be reached"));
        }
        return this.credentials.readerPasswords(tenant, warehouse.getId())
                .filter(passwords -> !passwords.isEmpty())
                .switchIfEmpty(Mono.error(Failed.engine("this data warehouse does not serve the lake")))
                .map(passwords -> new Engine(warehouse, address, passwords));
    }

    private Mono<Void> start(ServerWebExchange exchange, Caller caller, Engine engine, HttpHeaders headers, String sql) {
        Instant now = this.clock.instant();
        Running running = new Running(UUID.randomUUID().toString(), caller.tenant().getId(), caller.userId(),
                engine.warehouse().getId(), null, null, now, now);
        return Mono.deferContextual(context -> {
            // To its end whether the client stays or not: the engine has the statement, and only its answer says how to stop it.
            // The place is held until then, or hanging up would be a way round the number of statements a person may run.
            Mono<First> first = taken(running, engine, headers, sql).contextWrite(context).cache();
            Mono<First> known = first.flatMap(answer -> known(exchange, caller, answer)).contextWrite(context).cache();
            Mono<Void> abandoned = known.then().onErrorComplete()
                    .then(first.map(First::running).onErrorReturn(running)).flatMap(this::abandoned);
            return known.flatMap(answer -> answered(exchange, answer))
                    .onErrorResume(e -> abandoned.then(Mono.error(e)))
                    // A client gone before its first answer does not know what to ask next: its query is not kept for it.
                    .doOnCancel(() -> abandoned.subscribe(null,
                            e -> log.warn("SQL endpoint: a place of user {} was not given back: {}", caller.userId(), e.toString())));
        });
    }

    /** Takes a place, then has the engine take the statement. */
    private Mono<First> taken(Running running, Engine engine, HttpHeaders headers, String sql) {
        return this.queries.reserve(running, running.started().minus(this.settings.idleTimeout()), this.settings.maxRunningPerUser(),
                        this.settings.maxRunningPerOrganization())
                .flatMap(reserved -> !reserved
                        ? Mono.error(new Failed("QUERY_QUEUE_FULL", "too many statements are running: "
                        + this.settings.maxRunningPerUser() + " at once for a person, "
                        + this.settings.maxRunningPerOrganization() + " for an organization"))
                        : send(engine, HttpMethod.POST, "/v1/statement", headers, sql, 0, answer -> first(running, answer))
                        .onErrorMap(e -> !(e instanceof Failed), e -> {
                            log.warn("SQL endpoint: data warehouse {} did not take a statement: {}", engine.warehouse().getId(), e.toString());
                            return Failed.engine("the engine does not answer: is the data warehouse started?");
                        }));
    }

    /** Gives back the place of a statement nobody will follow, and stops its query if the engine has one. */
    private Mono<Void> abandoned(Running running) {
        return stop(running)
                .then(Mono.defer(() -> this.queries.finished(running.reservation(), this.clock.instant())))
                .then();
    }

    /** {@link #cancel}, whether the engine answers or not. */
    private Mono<Void> stop(Running running) {
        return Mono.defer(() -> cancel(running))
                .timeout(STOP_PATIENCE)
                .onErrorResume(e -> {
                    log.warn("SQL endpoint: query {} was not cancelled: {}", running.queryId(), e.toString());
                    return Mono.empty();
                });
    }

    private Mono<First> first(Running running, ClientResponse answer) {
        if (!answer.statusCode().is2xxSuccessful()) {
            return answer.releaseBody().then(Mono.error(Failed.engine("the engine refused the statement (HTTP "
                    + answer.statusCode().value() + "): it may be starting, retry")));
        }
        return DataBufferUtils.join(answer.bodyToFlux(DataBuffer.class), MAX_FIRST_ANSWER)
                .map(buffer -> {
                    EngineResultRewriter page = new EngineResultRewriter(this.settings.origin());
                    byte[] head = page.feed(bytes(buffer));
                    byte[] tail = page.finish();
                    if (page.queryId() == null) {
                        throw new IllegalStateException("the engine did not name the query");
                    }
                    return new First(new Running(running.reservation(), running.tenantId(), running.userId(), running.warehouseId(),
                            page.queryId(), page.nextPath(), running.started(), running.seen()), answer.headers().asHttpHeaders(),
                            head, tail, page.errorName(), page.refused());
                });
    }

    /** Written before the answer leaves: the client's next request must find its owner, and a query is in the action log. */
    private Mono<First> known(ServerWebExchange exchange, Caller caller, First first) {
        Running running = first.running();
        return this.queries.started(running.reservation(), running.queryId(), running.nextPath())
                .then(this.journal.taken(exchange, caller, running.warehouseId(), running.queryId()))
                .then(running.nextPath() == null
                        ? over(running, first.errorName(), null,
                        first.refused() ? refusal(exchange, caller, running.warehouseId(), running.queryId()) : Mono.empty())
                        : Mono.empty())
                .thenReturn(first);
    }

    private Mono<Void> answered(ServerWebExchange exchange, First first) {
        ServerHttpResponse response = answered(exchange, first.headers());
        return response.writeWith(Flux.just(response.bufferFactory().wrap(first.head()), response.bufferFactory().wrap(first.tail())))
                .timeout(this.settings.idleTimeout());
    }

    private static Failed tooLong() {
        return new Failed("NOT_SUPPORTED", "this statement is too long to be prepared through this endpoint ("
                + (TrinoHeaders.MAX_PREPARED_HEADER / 1024) + " KB once compressed, all prepared statements together): add "
                + "explicitPrepare=false to the JDBC URL, or write fewer values");
    }

    // ── The following pages ────────────────────────────────────────────────────────────────────

    /** @param path already matched against {@link EngineResultRewriter#PAGE} */
    Mono<Void> page(ServerWebExchange exchange, Caller caller, String queryId, String path) {
        HttpMethod method = exchange.getRequest().getMethod();
        return this.queries.find(caller.tenant().getId(), caller.userId(), queryId, path,
                        this.clock.instant().minus(LAST_PAGE_KEPT))
                .flatMap(running -> mayGoOn(caller, running)
                        // Refused from now on: the engine is not left working for a right that is gone.
                        .onErrorResume(Failed.class, e -> givenUp(exchange, caller, running, e).then(Mono.error(e)))
                        .flatMap(warehouse -> engine(caller.tenant(), warehouse))
                        .flatMap(engine -> this.queries.seen(running.reservation(), running.nextPath(), this.clock.instant())
                                .then(send(engine, method, path, pageHeaders(), null, 0,
                                        answer -> HttpMethod.DELETE.equals(method)
                                                ? cancelled(exchange, running, path, answer)
                                                : following(exchange, caller, running, path, answer))))
                        .onErrorResume(Failed.class, e -> failed(exchange, queryId, e.errorName(), e.getMessage()))
                        .onErrorResume(e -> !exchange.getResponse().isCommitted(), e -> {
                            log.warn("SQL endpoint: a page of query {} was not served: {}", queryId, e.toString());
                            return abandoned(running).then(failed(exchange, queryId, "REMOTE_HOST_GONE", "the engine does not answer any more"));
                        })
                        .thenReturn(true))
                // The query of somebody else, or of nobody: the same answer.
                .switchIfEmpty(Mono.defer(() -> SqlEndpointFilter.notFound(exchange).thenReturn(false)))
                .then();
    }

    /** The end of a query whose right is gone: its place is given back and, once, the refusal written. */
    private Mono<Void> givenUp(ServerWebExchange exchange, Caller caller, Running running, Failed why) {
        return stop(running)
                .then(Mono.defer(() -> this.queries.finished(running.reservation(), this.clock.instant())))
                .flatMap(first -> first && PERMISSION_DENIED.equals(why.errorName())
                        ? refusal(exchange, caller, running.warehouseId(), running.queryId()) : Mono.empty());
    }

    /** A right on the warehouse taken back between two pages stops the pages. */
    private Mono<DataWarehouse> mayGoOn(Caller caller, Running running) {
        return as(caller, this.rbac.hasPermission(caller.tenant(), CommonActions.DATAWAREHOUSE, running.warehouseId(),
                CommonActions.DATAWAREHOUSE_READ))
                .filter(Boolean::booleanValue)
                .flatMap(may -> this.repository.findDataWarehouseById(caller.tenant(), running.warehouseId()))
                .switchIfEmpty(Mono.error(new Failed(PERMISSION_DENIED, "you may not use this data warehouse any more")));
    }

    private static HttpHeaders pageHeaders() {
        HttpHeaders headers = new HttpHeaders();
        headers.set(TrinoHeaders.SOURCE, "graal-bi");
        return headers;
    }

    private Mono<Void> following(ServerWebExchange exchange, Caller caller, Running running, String path,
                                 ClientResponse answer) {
        if (answer.statusCode().is4xxClientError()) {
            // The engine does not know this page: the query is gone if it was its next one; an address made up is not.
            return answer.releaseBody().then(gone(running, path)).then(SqlEndpointFilter.notFound(exchange));
        }
        if (!answer.statusCode().is2xxSuccessful()) {
            exchange.getResponse().setStatusCode(answer.statusCode());
            return answer.releaseBody().then(exchange.getResponse().setComplete());
        }
        if (TrinoHeaders.tooLongToPrepare(exchange.getRequest().getHeaders(), answer.headers().asHttpHeaders())) {
            return answer.releaseBody().then(over(running, "NOT_SUPPORTED", null, Mono.empty())).then(Mono.error(tooLong()));
        }
        ServerHttpResponse response = answered(exchange, answer.headers().asHttpHeaders());
        EngineResultRewriter page = new EngineResultRewriter(this.settings.origin());
        Flux<byte[]> body = answer.bodyToFlux(DataBuffer.class)
                .map(buffer -> page.feed(bytes(buffer)))
                .concatWith(Mono.fromSupplier(page::finish))
                .onErrorResume(e -> stopped(running, page, e))
                // Recorded before the last bytes leave, so that the place is free when the client has them.
                .concatWith(Mono.defer(() -> (page.nextPath() != null
                        ? this.queries.seen(running.reservation(), page.nextPath(), this.clock.instant())
                        : over(running, page.errorName(), page.stopped() ? null : path, page.refused()
                        ? refusal(exchange, caller, running.warehouseId(), running.queryId()) : Mono.empty()))
                        .then(Mono.empty())));
        // A client that stops reading keeps its connection, and what was read for it, no longer than an idle statement.
        return response.writeWith(body.filter(bytes -> bytes.length > 0).map(bytes -> response.bufferFactory().wrap(bytes)))
                .timeout(this.settings.idleTimeout());
    }

    /** The client has read the beginning of this page: its end says why there is no more, and the engine is not left working. */
    private Mono<byte[]> stopped(Running running, EngineResultRewriter page, Throwable e) {
        Failed told = e instanceof EngineResultRewriter.TooLarge ? new Failed("NOT_SUPPORTED", e.getMessage())
                : Failed.engine("the engine stopped in the middle of its answer: retry");
        log.warn("SQL endpoint: a page of query {} was not served whole: {}", running.queryId(), e.toString());
        return stop(running).then(Mono.fromSupplier(() -> page.stop(running.queryId(), told.errorName(), told.getMessage())));
    }

    private Mono<Void> cancelled(ServerWebExchange exchange, Running running, String path, ClientResponse answer) {
        // A partial cancel stops a stage, the query goes on.
        Mono<Void> over = path.contains("/partialCancel/") ? Mono.empty() : over(running, "USER_CANCELED", null, Mono.empty());
        if (answer.statusCode().is4xxClientError()) {
            return answer.releaseBody().then(gone(running, path)).then(SqlEndpointFilter.notFound(exchange));
        }
        exchange.getResponse().setStatusCode(answer.statusCode());
        return answer.releaseBody().then(over).then(exchange.getResponse().setComplete());
    }

    /** The engine does not know a page: the query is gone if it was its next one; an address made up is not. */
    private Mono<Void> gone(Running running, String path) {
        return path.equals(running.nextPath())
                ? this.queries.finished(running.reservation(), this.clock.instant()).then() : Mono.empty();
    }

    /**
     * The trace of a statement: who, which engine, how long, how it ended. Never its text, never an address of a page.
     * Once: a last page asked again ends nothing. {@code line}, what the action log still has to say of this end, is
     * written then, and only then.
     */
    private Mono<Void> over(Running running, String errorName, String lastPage, Mono<Void> line) {
        Instant now = this.clock.instant();
        Mono<Boolean> ended = lastPage == null ? this.queries.finished(running.reservation(), now)
                : this.queries.answeredLast(running.reservation(), lastPage, now);
        return ended.doOnNext(first -> {
            if (first) {
                log.info("SQL endpoint: query {} of user {} (organization {}) on data warehouse {} ended {} after {} ms",
                        running.queryId(), running.userId(), running.tenantId(), running.warehouseId(),
                        errorName == null ? "FINISHED" : errorName, Duration.between(running.started(), now).toMillis());
            }
        }).filter(Boolean::booleanValue).flatMap(first -> line);
    }

    /** Cancels on its engine a query nobody reads any more. */
    Mono<Void> cancel(Running running) {
        if (running.nextPath() == null) {
            return Mono.empty();
        }
        log.info("SQL endpoint: query {} of user {} (organization {}) on data warehouse {} cancelled: nobody reads it, it ran too long, its right is gone, or its result cannot be carried",
                running.queryId(), running.userId(), running.tenantId(), running.warehouseId());
        Tenant tenant = new Tenant();
        tenant.setId(running.tenantId());
        return this.repository.findDataWarehouseById(tenant, running.warehouseId())
                .flatMap(warehouse -> engine(tenant, warehouse))
                .flatMap(engine -> send(engine, HttpMethod.DELETE, running.nextPath(), pageHeaders(), null, 0, ClientResponse::releaseBody));
    }

    // ── To the engine ──────────────────────────────────────────────────────────────────────────

    /** Under graal-api's account of the engine; its previous password too, while an engine is being replaced. */
    private <T> Mono<T> send(Engine engine, HttpMethod method, String path, HttpHeaders headers, String body, int password,
                             java.util.function.Function<ClientResponse, Mono<T>> answer) {
        HttpHeaders authenticated = new HttpHeaders();
        authenticated.addAll(headers);
        authenticated.setBasicAuth(this.credentials.readerUser(), engine.passwords().get(password), StandardCharsets.UTF_8);
        return this.engines.exchange(engine.address(), method, path, authenticated, body, response -> {
            if (response.statusCode().value() == HttpStatus.UNAUTHORIZED.value() && password + 1 < engine.passwords().size()) {
                return response.releaseBody().then(send(engine, method, path, headers, body, password + 1, answer));
            }
            return answer.apply(response);
        });
    }

    private static ServerHttpResponse answered(ServerWebExchange exchange, HttpHeaders engine) {
        ServerHttpResponse response = exchange.getResponse();
        response.setStatusCode(HttpStatus.OK);
        response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
        TrinoHeaders.fromEngine(engine, response.getHeaders());
        return response;
    }

    private static String ownQueryId() {
        return "graal_" + UUID.randomUUID().toString().replace("-", "");
    }

    private Mono<Void> failed(ServerWebExchange exchange, String errorName, String message) {
        return failed(exchange, ownQueryId(), errorName, message);
    }

    /** The line of a refusal; one that cannot be written does not fail the answer that says it. */
    private Mono<Void> refusal(ServerWebExchange exchange, Caller caller, String warehouseId, String queryId) {
        return Mono.defer(() -> this.journal.refused(exchange, caller, warehouseId, queryId))
                .onErrorResume(e -> {
                    log.error("SQL endpoint: the refusal of query {} to user {} was not written: {}", queryId, caller.userId(),
                            e.toString());
                    return Mono.empty();
                });
    }

    private Mono<Void> failed(ServerWebExchange exchange, String queryId, String errorName, String message) {
        ServerHttpResponse response = exchange.getResponse();
        response.setStatusCode(HttpStatus.OK);
        response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
        byte[] body = TrinoMessages.failed(queryId, this.settings.origin(), errorName, message).toString().getBytes(StandardCharsets.UTF_8);
        return response.writeWith(Mono.just(response.bufferFactory().wrap(body)));
    }

    private static byte[] bytes(DataBuffer buffer) {
        byte[] bytes = new byte[buffer.readableByteCount()];
        buffer.read(bytes);
        DataBufferUtils.release(buffer);
        return bytes;
    }
}
