package graal.systems.system.api.sqlendpoint;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.AuthenticationType;
import graal.systems.core.InternalAuthentication;
import graal.systems.core.Tenant;
import graal.systems.security.rbac.CallerIdentity;
import graal.systems.security.rbac.RbacService;
import graal.systems.system.DataWarehouse;
import graal.systems.system.adapter.SqlEndpointJournal;
import graal.systems.system.adapter.DataWarehouseRepositoryAdapter;
import graal.systems.system.adapter.EngineWriterCredentialsAdapter;
import graal.systems.system.adapter.SqlEndpointAuthenticator.Caller;
import graal.systems.system.adapter.SqlEndpointQueryRepositoryAdapter;
import graal.systems.system.lake.LakeEngineFixture;
import graal.systems.system.port.DataWarehouseManagerInputPort;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.reactive.function.client.ClientResponse;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.function.Function;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The place of a statement, and its query on the engine, when a client hangs up or an answer goes wrong (ADR 0139). */
class SqlEndpointRelayTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final int LIMIT = 3;

    /** An engine that takes every statement, and answers when it is told to. */
    private static final class Engine extends EngineClient {
        private final List<Sinks.One<ClientResponse>> taken = new CopyOnWriteArrayList<>();
        private final List<String> cancelled = new CopyOnWriteArrayList<>();
        private final List<String> asked = new CopyOnWriteArrayList<>();
        private Supplier<Mono<ClientResponse>> page = Mono::never;

        @Override
        <T> Mono<T> exchange(SqlEngineAddresses.Address address, HttpMethod method, String path, HttpHeaders headers, String body,
                             Function<ClientResponse, Mono<T>> answer) {
            return Mono.defer(() -> {
                if (HttpMethod.DELETE.equals(method)) {
                    this.cancelled.add(path);
                    return Mono.just(ClientResponse.create(HttpStatus.NO_CONTENT).build());
                }
                if (HttpMethod.GET.equals(method)) {
                    this.asked.add(path);
                    return this.page.get();
                }
                Sinks.One<ClientResponse> statement = Sinks.one();
                this.taken.add(statement);
                return statement.asMono();
            }).flatMap(answer);
        }

        void answer(int statement) {
            this.taken.get(statement).tryEmitValue(json("{\"id\":\"" + query(statement) + "\",\"nextUri\":\"https://engine:8443"
                    + firstPage(statement) + "\",\"stats\":{\"state\":\"QUEUED\"}}")).orThrow();
        }

        static ClientResponse json(String body) {
            return ClientResponse.create(HttpStatus.OK).header(HttpHeaders.CONTENT_TYPE, "application/json").body(body).build();
        }

        static String query(int statement) {
            return "20261225_000000_0000" + statement + "_abcde";
        }

        static String firstPage(int statement) {
            return "/v1/statement/queued/" + query(statement) + "/slug/1";
        }
    }

    /** The table of the running statements, for one person. */
    private static final class Places implements SqlEndpointQueryRepositoryAdapter {
        private final Map<String, Running> held = new ConcurrentHashMap<>();
        private final Map<String, Running> last = new ConcurrentHashMap<>();

        @Override
        public Mono<Boolean> reserve(Running running, Instant alive, int perUser, int perOrganization) {
            return Mono.fromSupplier(() -> this.held.size() < perUser && this.held.put(running.reservation(), running) == null);
        }

        @Override
        public Mono<Void> started(String reservation, String queryId, String nextPath) {
            return Mono.fromRunnable(() -> this.held.computeIfPresent(reservation, (key, r) -> new Running(key, r.tenantId(), r.userId(),
                    r.warehouseId(), queryId, nextPath, r.started(), r.seen())));
        }

        @Override
        public Mono<Void> seen(String reservation, String nextPath, Instant now) {
            return Mono.fromRunnable(() -> this.held.computeIfPresent(reservation, (key, r) -> new Running(key, r.tenantId(), r.userId(),
                    r.warehouseId(), r.queryId(), nextPath, r.started(), now)));
        }

        @Override
        public Mono<Boolean> finished(String reservation, Instant now) {
            return Mono.fromSupplier(() -> this.held.remove(reservation) != null);
        }

        @Override
        public Mono<Boolean> answeredLast(String reservation, String lastPage, Instant now) {
            return Mono.fromSupplier(() -> {
                Running over = this.held.remove(reservation);
                return over != null && this.last.put(lastPage, over) == null;
            });
        }

        @Override
        public Mono<Running> find(String tenantId, String userId, String queryId, String lastPage, Instant since) {
            return Flux.fromIterable(this.held.values()).filter(r -> queryId.equals(r.queryId())).next()
                    .switchIfEmpty(Mono.fromSupplier(() -> this.last.get(lastPage)));
        }

        @Override
        public Flux<Running> expire(Instant idle, Instant tooOld, Instant now) {
            return Flux.empty();
        }

        @Override
        public Mono<Void> purge(Instant before) {
            return Mono.empty();
        }
    }

    private final Engine engine = new Engine();
    private final LakeEngineFixture lake = new LakeEngineFixture();
    private final Places places = new Places();
    private final List<String> journal = new CopyOnWriteArrayList<>();
    private Mono<Void> journalled = Mono.empty();
    private final List<String> refusals = new CopyOnWriteArrayList<>();
    private final RbacService rbac = mock(RbacService.class);
    private final SqlEndpointRelay relay = relay();
    private final Caller caller = caller();

    private SqlEndpointRelay relay() {
        DataWarehouse warehouse = new DataWarehouse();
        warehouse.setId("dwh-1");
        warehouse.setEngineDecisions(true);
        DataWarehouseManagerInputPort warehouses = mock(DataWarehouseManagerInputPort.class);
        when(warehouses.findTenantTrino(any())).thenReturn(Mono.just(warehouse));
        DataWarehouseRepositoryAdapter repository = mock(DataWarehouseRepositoryAdapter.class);
        when(repository.findDataWarehouseById(any(), anyString())).thenReturn(Mono.just(warehouse));
        EngineWriterCredentialsAdapter accounts = mock(EngineWriterCredentialsAdapter.class);
        when(accounts.readerUser()).thenReturn("graal_reader");
        when(accounts.readerPasswords(any(), anyString())).thenReturn(Mono.just(List.of("xxxxxxxx")));
        when(rbac.callerIdentity()).thenReturn(Mono.just(new CallerIdentity("user", "u1", false, false)));
        when(rbac.hasPermission(any(Tenant.class), anyString(), anyString(), anyString())).thenReturn(Mono.just(true));
        return new SqlEndpointRelay(new SqlEndpointSettings(true, "sql.example.org", LIMIT, 50, Duration.ofHours(1), Duration.ofMinutes(5),
                Duration.ofSeconds(30), 20), warehouses, repository, accounts, rbac, this.places,
                new SqlEndpointJournal() {
                    @Override
                    public Mono<Void> taken(ServerWebExchange exchange, Caller who, String warehouseId, String queryId) {
                        return Mono.defer(() -> {
                            SqlEndpointRelayTest.this.journal.add(who.userId() + " " + warehouseId + " " + queryId);
                            return SqlEndpointRelayTest.this.journalled;
                        });
                    }

                    @Override
                    public Mono<Void> refused(ServerWebExchange exchange, Caller who, String warehouseId, String queryId) {
                        return Mono.fromRunnable(() -> SqlEndpointRelayTest.this.refusals.add(
                                who.userId() + " " + warehouseId + " " + queryId));
                    }
                },
                any -> new SqlEngineAddresses.Address(URI.create("https://engine:8443"), "certificate"), this.engine,
                this.lake.port(false), InstantSource.system());
    }

    private static Caller caller() {
        Tenant tenant = new Tenant();
        tenant.setId("1");
        Instant until = Instant.now().plusSeconds(600);
        Jwt jwt = Jwt.withTokenValue("t").header("alg", "none").subject("u1").issuedAt(Instant.now()).expiresAt(until).build();
        return new Caller(tenant, "u1", new InternalAuthentication("1", AuthenticationType.USER, null, jwt, List.of(), false, null), until);
    }

    /** What a client sends, and what it has received of the answer. */
    private record Request(MockServerWebExchange exchange, Disposable connection) {

        void hangUp() {
            this.connection.dispose();
        }

        JsonNode answer() {
            return JSON.readTree(this.exchange.getResponse().getBodyAsString().block(Duration.ofSeconds(10)));
        }

        String error() {
            return answer().path("error").path("errorName").asString("");
        }
    }

    private Request post(String sql) {
        return post(MockServerWebExchange.from(MockServerHttpRequest.post("/v1/statement")), sql);
    }

    private Request post(MockServerWebExchange exchange, String sql) {
        return new Request(exchange, this.relay.statement(exchange, this.caller, sql).subscribe());
    }

    /** The engine has it. */
    private Request taken(int statement) {
        Request request = post("SELECT " + statement);
        await().until(() -> this.engine.taken.size() == statement + 1);
        return request;
    }

    private MockServerWebExchange page(String path) {
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get(path));
        this.relay.page(exchange, this.caller, Engine.query(0), path).block(Duration.ofSeconds(10));
        return exchange;
    }

    private static JsonNode json(MockServerWebExchange exchange) {
        return JSON.readTree(exchange.getResponse().getBodyAsString().block(Duration.ofSeconds(10)));
    }

    @Test
    @DisplayName("a refusal already in the engine's first answer is written too, once")
    void refusedInTheFirstAnswer() {
        Request request = taken(0);
        this.engine.taken.get(0).tryEmitValue(Engine.json("{\"id\":\"" + Engine.query(0) + "\",\"stats\":{\"state\":\"FAILED\"},"
                + "\"error\":{\"errorName\":\"PERMISSION_DENIED\",\"message\":\"Access Denied: no\"}}")).orThrow();
        await().until(() -> request.connection().isDisposed());
        assertThat(this.refusals).containsExactly("u1 dwh-1 " + Engine.query(0));
    }

    @Test
    @DisplayName("an account that cannot read the lake is refused, and the refusal is written under the answer's own name")
    void refusedBeforeAnyEngine() {
        when(this.rbac.callerIdentity()).thenReturn(Mono.just(new CallerIdentity("identity", "u1", false, false)));
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.post("https://sql.example.org/v1/statement"));
        this.relay.statement(exchange, this.caller, "SELECT 1").block(Duration.ofSeconds(30));

        String body = exchange.getResponse().getBodyAsString().block(Duration.ofSeconds(30));
        assertThat(body).contains("PERMISSION_DENIED");
        String query = LakeEngineFixture.JSON.readTree(body).path("id").asString();
        assertThat(this.refusals).containsExactly("u1 null " + query);
        assertThat(this.journal).isEmpty();
    }

    @Test
    @DisplayName("a table nobody may name never reaches the engine: forbidden or missing, one answer, and one line in the action log")
    void namedBeforeTheEngine() {
        List<JsonNode> told = new ArrayList<>();
        for (String table : List.of("private_stuff", "nosuch", "\"private_stuff$files\"")) {
            for (String shape : List.of("SELECT nosuch FROM iceberg.t_1.%s", "DESCRIBE iceberg.t_1.%s",
                    "SELECT * FROM iceberg.t_1.people WHERE id IN (SELECT 1 FROM iceberg.t_1.%s)")) {
                Request request = post(shape.formatted(table));
                await().until(() -> request.connection().isDisposed());
                told.add(request.answer().path("error"));
                assertThat(this.refusals).containsExactly("u1 dwh-1 " + request.answer().path("id").asString());
                this.refusals.clear();
            }
        }
        assertThat(told).allSatisfy(error -> assertThat(error).isEqualTo(told.getFirst()));
        assertThat(told.getFirst().path("errorCode").asInt()).isEqualTo(4);
        assertThat(told.getFirst().path("message").asString()).isEqualTo(TrinoMessages.DENIED);
        assertThat(this.engine.taken).isEmpty();
        assertThat(this.journal).isEmpty();
        assertThat(this.places.held).isEmpty();
    }

    @Test
    @DisplayName("rights that cannot be read let nothing through, and the client is told to come back")
    void rightsUnknown() {
        this.lake.failCatalog(new IllegalStateException("no database"));
        Request request = post("SELECT id FROM iceberg.t_1.people");
        await().until(() -> request.connection().isDisposed());
        assertThat(request.error()).isEqualTo("GENERIC_INTERNAL_ERROR");
        assertThat(request.answer().at("/error/message").asString()).contains("retry").doesNotContain("database");
        assertThat(this.engine.taken).isEmpty();
        assertThat(this.refusals).isEmpty();
    }

    @Test
    @DisplayName("hanging up is no way round the limit: a place is held for as long as the engine has not answered")
    void hangingUpKeepsThePlace() {
        for (int i = 0; i < LIMIT; i++) {
            taken(i).hangUp();
        }
        for (int i = 0; i < 20; i++) {
            Request refused = post("SELECT 1");
            await().until(() -> refused.connection().isDisposed());
            assertThat(refused.error()).isEqualTo("QUERY_QUEUE_FULL");
        }
        assertThat(this.engine.taken).hasSize(LIMIT);
        assertThat(this.places.held).hasSize(LIMIT);
    }

    @Test
    @DisplayName("once the engine answers a client that is gone, its query is written down, cancelled, and its place given back")
    void goneBeforeTheAnswer() {
        List<String> pages = new ArrayList<>();
        List<String> lines = new ArrayList<>();
        for (int i = 0; i < LIMIT; i++) {
            taken(i).hangUp();
            pages.add(Engine.firstPage(i));
            lines.add("u1 dwh-1 " + Engine.query(i));
        }
        for (int i = 0; i < LIMIT; i++) {
            this.engine.answer(i);
        }
        await().until(this.places.held::isEmpty);
        assertThat(this.engine.cancelled).containsExactlyInAnyOrderElementsOf(pages);
        assertThat(this.journal).containsExactlyInAnyOrderElementsOf(lines);
        taken(LIMIT);
    }

    @Test
    @DisplayName("a client that stays has its answer once the query is written down, and keeps its place")
    void answered() {
        Sinks.Empty<Void> line = Sinks.empty();
        this.journalled = line.asMono();
        Request request = taken(0);
        this.engine.answer(0);
        await().until(() -> !this.journal.isEmpty());
        assertThat(request.exchange().getResponse().isCommitted()).isFalse();
        line.tryEmitEmpty().orThrow();
        await().until(() -> request.connection().isDisposed());
        assertThat(request.answer().path("nextUri").asString()).isEqualTo("https://sql.example.org" + Engine.firstPage(0));
        assertThat(this.engine.cancelled).isEmpty();
        assertThat(this.places.held).hasSize(1);
    }

    @Test
    @DisplayName("a client that hangs up while its first answer is sent: one line in the action log, and one query cancelled")
    void goneDuringTheAnswer() {
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.post("/v1/statement"));
        exchange.getResponse().setWriteHandler(body -> Mono.never());
        Request request = post(exchange, "SELECT 0");
        await().until(() -> this.engine.taken.size() == 1);
        this.engine.answer(0);
        await().until(() -> exchange.getResponse().isCommitted());
        request.hangUp();
        await().until(this.places.held::isEmpty);
        assertThat(this.engine.cancelled).containsExactly(Engine.firstPage(0));
        assertThat(this.journal).hasSize(1);
    }

    @Test
    @DisplayName("a query that cannot be written down is cancelled, not left to run")
    void notWrittenDown() {
        this.journalled = Mono.error(new IllegalStateException("no database"));
        Request request = taken(0);
        this.engine.answer(0);
        await().until(() -> request.connection().isDisposed());
        assertThat(this.engine.cancelled).containsExactly(Engine.firstPage(0));
        assertThat(this.places.held).isEmpty();
    }

    @Test
    @DisplayName("an engine that fails to take a statement leaves no place held")
    void engineFails() {
        Request request = taken(0);
        this.engine.taken.getFirst().tryEmitError(new java.io.IOException("connection reset by 10.42.0.7")).orThrow();
        await().until(() -> request.connection().isDisposed());
        assertThat(request.error()).isEqualTo("REMOTE_HOST_GONE");
        assertThat(this.places.held).isEmpty();
    }

    @Test
    @DisplayName("a page that cannot be served ends the statement here, and its query on the engine")
    void pageLost() {
        taken(0);
        this.engine.answer(0);
        await().until(() -> this.places.held.values().stream().anyMatch(running -> running.nextPath() != null));
        this.engine.page = () -> Mono.error(new java.io.IOException("connection reset"));
        assertThat(json(page(Engine.firstPage(0))).path("error").path("errorName").asString()).isEqualTo("REMOTE_HOST_GONE");
        assertThat(this.engine.cancelled).containsExactly(Engine.firstPage(0));
        assertThat(this.places.held).isEmpty();
    }

    @Test
    @DisplayName("a page ended here is not served again as a last page is: its query is cancelled, the engine has nothing more to say")
    void stoppedPageNotServedAgain() {
        taken(0);
        this.engine.answer(0);
        await().until(() -> this.places.held.values().stream().anyMatch(running -> running.nextPath() != null));
        this.engine.page = () -> Mono.just(Engine.json("{\"id\":\"" + Engine.query(0) + "\",\"data\":[[1],[\""
                + "a".repeat(EngineResultRewriter.MAX_ROW + 1) + "\"]],\"stats\":{\"state\":\"FINISHED\"}}"));
        JsonNode ended = json(page(Engine.firstPage(0)));
        assertThat(ended.path("data").toString()).isEqualTo("[[1]]");
        assertThat(ended.path("error").path("errorName").asString()).isEqualTo("NOT_SUPPORTED");
        assertThat(this.engine.cancelled).containsExactly(Engine.firstPage(0));
        assertThat(page(Engine.firstPage(0)).getResponse().getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(this.engine.asked).hasSize(1);
    }

    @Test
    @DisplayName("the last page of a query is served again: it was whole")
    void lastPageServedAgain() {
        taken(0);
        this.engine.answer(0);
        await().until(() -> this.places.held.values().stream().anyMatch(running -> running.nextPath() != null));
        this.engine.page = () -> Mono.just(Engine.json("{\"id\":\"" + Engine.query(0) + "\",\"data\":[[1]],\"stats\":{\"state\":\"FINISHED\"}}"));
        for (int i = 0; i < 2; i++) {
            assertThat(json(page(Engine.firstPage(0))).path("data").toString()).isEqualTo("[[1]]");
        }
        assertThat(this.engine.cancelled).isEmpty();
        assertThat(this.places.held).isEmpty();
    }

    @Test
    @DisplayName("a statement too long is refused before it waits for its turn: what waits is held")
    void tooLongToWait() {
        StatementReaders readers = (StatementReaders) ReflectionTestUtils.getField(this.relay, "readers");
        CountDownLatch busy = new CountDownLatch(1);
        readers.read(this.caller, () -> {
            busy.await();
            return true;
        }).subscribe();
        try {
            Request waits = post("SELECT 1");
            Request tooLong = post("SELECT '" + "a".repeat(BiSqlClassifier.MAX_LENGTH) + "'");
            assertThat(tooLong.connection().isDisposed()).isTrue();
            assertThat(tooLong.error()).isEqualTo("NOT_SUPPORTED");
            assertThat(waits.connection().isDisposed()).isFalse();
            assertThat(this.engine.taken).isEmpty();
        } finally {
            busy.countDown();
        }
        await().until(() -> this.engine.taken.size() == 1);
    }
}
