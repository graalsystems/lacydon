// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.scheduler.planning.steps;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import graal.systems.core.Tenant;
import graal.systems.system.AgentTask;
import graal.systems.system.CatalogTask;
import graal.systems.system.DataConnection;
import graal.systems.system.HttpTask;
import graal.systems.system.OpenedConnection;
import graal.systems.system.Task;
import graal.systems.system.WaitTask;
import graal.systems.system.Workflow;
import graal.systems.system.WorkflowRun;
import graal.systems.system.WorkflowRunStep;
import graal.systems.system.adapter.WorkflowAiAdapter;
import graal.systems.system.domain.WorkflowCondition;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import reactor.core.publisher.Mono;

import java.io.IOException;
import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Les exécuteurs des étapes d'appel (ADR 0102) contre un vrai serveur HTTP local : connexion (base, jeton porteur,
 * CIDR permis), statut attendu et condition de succès, A2A, OpenMetadata (ingestion, qualité), capteur HTTP ; le refus
 * d'une destination interne sans connexion ; et l'échec nommé d'un fournisseur d'agent inconnu (ADR 0102 §7).
 */
class StepExecutorsTest {

    private HttpServer server;
    private final Map<String, String> answers = new ConcurrentHashMap<>();
    private final List<String> seen = new CopyOnWriteArrayList<>();
    private WorkflowHttp http;
    private Connections connections;
    private OpenedConnection connection;

    @BeforeEach
    void start() throws IOException {
        this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        this.server.createContext("/", this::handle);
        this.server.start();
        DataConnection c = new DataConnection();
        c.setId("c-1");
        c.setType(DataConnection.HTTP);
        c.setBaseUrl("http://127.0.0.1:" + this.server.getAddress().getPort());
        c.setAuthType("bearer");
        this.connection = new OpenedConnection(c, "s3cr3t");
        this.http = new WorkflowHttp();
        // La boucle locale n'est jamais permise hors du banc : il l'ouvre, à lui seul.
        this.http.permitLoopbackForTests();
        this.connections = new Connections(null) {
            @Override
            public Mono<OpenedConnection> open(StepCall call, String connectionId) {
                return Mono.just(StepExecutorsTest.this.connection);
            }
        };
    }

    @AfterEach
    void stop() {
        this.server.stop(0);
    }

    private void handle(HttpExchange exchange) throws IOException {
        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        String key = exchange.getRequestMethod() + " " + exchange.getRequestURI().getPath();
        // Ce qui est VRAIMENT parti sur le fil : le chemin encodé.
        this.seen.add(exchange.getRequestMethod() + " " + exchange.getRequestURI().getRawPath() + " "
                + exchange.getRequestHeaders().getFirst("Authorization") + " " + body);
        String answer = this.answers.getOrDefault(key, "404|{}");
        int bar = answer.indexOf('|');
        byte[] bytes = answer.substring(bar + 1).getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(Integer.parseInt(answer.substring(0, bar)), bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    private static StepCall call(Task task, Map<String, Object> state) {
        Tenant tenant = new Tenant();
        tenant.setId("t");
        Workflow workflow = new Workflow();
        workflow.setId("wf");
        WorkflowRun run = new WorkflowRun();
        run.setId("wr");
        run.setProjectId("p");
        run.setCreated(Instant.parse("2026-11-03T08:00:00Z"));
        WorkflowCondition.Context context = new WorkflowCondition.Context(
                Map.of("extract", new WorkflowCondition.Outcome("succeeded", Map.of("table", "orders"), null)), Map.of());
        return new StepCall(tenant, workflow, run, task, new WorkflowRunStep("wr", "t", task.getName(), 1, null, null, "running", null,
                Instant.now(), Instant.now()), state, context, Instant.parse("2026-11-03T09:00:00Z"));
    }

    @Test
    @DisplayName("http : base de la connexion, jeton porteur, gabarits, statut et condition de succès")
    void httpCall() {
        this.answers.put("POST /v1/tables/orders", "201|{\"rows\": 12, \"state\": \"ok\"}");
        HttpTask task = new HttpTask();
        task.setName("api");
        task.setConnectionId("c-1");
        task.setMethod("POST");
        task.setPath("/v1/tables/{{ steps.extract.outputs.table }}");
        task.setBody("{\"table\": \"{{ steps.extract.outputs.table }}\"}");
        task.setSuccessCondition("response.body.state == 'ok' && response.body.rows > 10");
        StepResult result = new HttpStepExecutor(this.http, this.connections).start(call(task, Map.of())).block();
        assertThat(result).isInstanceOf(StepResult.Done.class);
        assertThat(((StepResult.Done) result).outputs()).containsEntry("status", 201)
                .containsEntry("body", Map.of("rows", 12, "state", "ok"));
        assertThat(this.seen).containsExactly("POST /v1/tables/orders Bearer s3cr3t {\"table\": \"orders\"}");

        task.setExpectedStatus(List.of(200));
        assertThat(new HttpStepExecutor(this.http, this.connections).start(call(task, Map.of())).block())
                .isInstanceOfSatisfying(StepResult.Failed.class, f -> assertThat(f.error()).isEqualTo("HTTP 201 not expected"));
    }

    @Test
    @DisplayName("http sans connexion : une adresse interne est refusée")
    void internalUrlRefused() {
        HttpTask task = new HttpTask();
        task.setName("api");
        task.setUrl("http://127.0.0.1:" + this.server.getAddress().getPort() + "/x");
        WorkflowHttp dns = new WorkflowHttp();
        dns.setAllowedCidrs("127.0.0.0/8");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> new HttpStepExecutor(dns, this.connections).start(call(task, Map.of())).block())
                .hasMessageContaining("destination refused");
        assertThat(this.seen).isEmpty();
    }

    @Test
    @DisplayName("agent : un fournisseur inconnu échoue en le nommant, sans appel ni repli sur llm (ADR 0102 §7)")
    void unknownProviderFailsNamed() {
        AtomicInteger llmCalls = new AtomicInteger();
        WorkflowAiAdapter llm = (WorkflowAiAdapter) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{WorkflowAiAdapter.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "chat", "embeddings", "retrieve" -> {
                        llmCalls.incrementAndGet();
                        yield Mono.just(Map.of("text", "réponse de la passerelle"));
                    }
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> "WorkflowAiAdapter de test";
                });
        StaticListableBeanFactory beans = new StaticListableBeanFactory();
        beans.addBean("ai", llm);
        AgentStepExecutor executor = new AgentStepExecutor(beans.getBeanProvider(WorkflowAiAdapter.class), this.http, this.connections);
        AgentTask task = new AgentTask();
        task.setName("fix");
        task.setProvider("plateforme_tierce");
        task.setConnectionId("c-1");
        task.setPrompt("Corriger la table");
        for (Supplier<Mono<StepResult>> attempt : List.<Supplier<Mono<StepResult>>>of(
                () -> executor.start(call(task, Map.of())), () -> executor.poll(call(task, Map.of("started", true))))) {
            assertThatThrownBy(() -> attempt.get().block())
                    .hasMessageContaining("étape « fix » : provider « plateforme_tierce » inconnu (a2a, llm)");
        }
        assertThat(llmCalls).hasValue(0);
        assertThat(this.seen).isEmpty();

        // Le témoin : le même exécuteur sert bien llm par la passerelle.
        task.setProvider(AgentTask.LLM);
        assertThat(executor.start(call(task, Map.of())).block()).isInstanceOf(StepResult.Done.class);
        assertThat(llmCalls).hasValue(1);
    }

    @Test
    @DisplayName("agent a2a : message/send, tâche en cours, puis tasks/get jusqu'à completed")
    void a2a() {
        this.answers.put("POST /a2a", "200|{\"jsonrpc\": \"2.0\", \"id\": \"1\", \"result\": {\"kind\": \"task\", \"id\": \"task-9\","
                + " \"status\": {\"state\": \"working\"}}}");
        AgentTask task = new AgentTask();
        task.setName("ask");
        task.setProvider(AgentTask.A2A);
        task.setConnectionId("c-1");
        task.setPath("/a2a");
        task.setPrompt("Bonjour");
        AgentStepExecutor executor = new AgentStepExecutor(null, this.http, this.connections);
        StepResult first = executor.start(call(task, Map.of())).block();
        assertThat(first).isInstanceOfSatisfying(StepResult.Pending.class, p -> assertThat(p.state()).containsEntry("task_id", "task-9"));
        assertThat(this.seen.getFirst()).contains("\"method\":\"message/send\"").contains("\"text\":\"Bonjour\"");
        this.answers.put("POST /a2a", "200|{\"jsonrpc\": \"2.0\", \"id\": \"2\", \"result\": {\"kind\": \"task\", \"id\": \"task-9\","
                + " \"status\": {\"state\": \"completed\"}, \"artifacts\": [{\"name\": \"answer\", \"parts\": [{\"kind\": \"text\", \"text\": \"42\"}]}]}}");
        StepResult done = executor.poll(call(task, ((StepResult.Pending) first).state())).block();
        assertThat(done).isInstanceOfSatisfying(StepResult.Done.class, d -> assertThat(d.outputs()).containsEntry("text", "42"));
        assertThat(this.seen.get(1)).contains("\"method\":\"tasks/get\"").contains("task-9");
    }

    @Test
    @DisplayName("OpenMetadata : ingestion déclenchée puis suivie ; qualité au-delà du seuil en échec")
    void openMetadata() {
        this.answers.put("GET /api/v1/services/ingestionPipelines/name/pg.lineage", "200|{\"id\": \"ip-1\"}");
        this.answers.put("POST /api/v1/services/ingestionPipelines/trigger/ip-1", "200|{}");
        CatalogTask task = new CatalogTask();
        task.setName("ingest");
        task.setConnectionId("c-1");
        task.setAction("run_ingestion");
        task.setPipeline("pg.lineage");
        CatalogStepExecutor executor = new CatalogStepExecutor(this.http, this.connections);
        StepResult first = executor.start(call(task, Map.of())).block();
        assertThat(first).isInstanceOf(StepResult.Pending.class);
        this.answers.put("GET /api/v1/services/ingestionPipelines/pg.lineage/pipelineStatus",
                "200|{\"data\": [{\"runId\": \"r1\", \"pipelineState\": \"running\", \"timestamp\": 1}, {\"runId\": \"r2\", \"pipelineState\": \"success\", \"timestamp\": 2}]}");
        assertThat(executor.poll(call(task, ((StepResult.Pending) first).state())).block())
                .isInstanceOfSatisfying(StepResult.Done.class, d -> assertThat(d.outputs()).containsEntry("state", "success").containsEntry("run_id", "r2"));

        this.answers.put("GET /api/v1/dataQuality/testCases", "200|{\"data\": [{\"name\": \"not_null\", \"testCaseResult\": {\"testCaseStatus\": \"Success\"}},"
                + " {\"name\": \"unique\", \"testCaseResult\": {\"testCaseStatus\": \"Failed\", \"result\": \"3 duplicates\"}}]}");
        CatalogTask quality = new CatalogTask();
        quality.setName("dq");
        quality.setConnectionId("c-1");
        quality.setAction("check_quality");
        quality.setEntity("pg.analytics.marts.orders");
        StepResult checked = executor.start(call(quality, Map.of())).block();
        assertThat(checked).isInstanceOfSatisfying(StepResult.Failed.class, f -> {
            assertThat(f.error()).isEqualTo("1 data quality test(s) failed on pg.analytics.marts.orders (tolerated: 0)");
            assertThat(f.outputs()).containsEntry("total", 2).containsEntry("success", 1);
        });
        quality.setMaxFailures(1);
        assertThat(executor.start(call(quality, Map.of())).block()).isInstanceOf(StepResult.Done.class);
    }

    @Test
    @DisplayName("capteur http : pas encore, puis la condition est vraie")
    void httpSensor() {
        this.answers.put("GET /status", "200|{\"ready\": false}");
        WaitTask task = new WaitTask();
        task.setName("ready");
        task.setSensor(WaitTask.HTTP);
        task.setConnectionId("c-1");
        task.setPath("/status");
        task.setCondition("response.body.ready");
        WaitStepExecutor executor = new WaitStepExecutor(this.http, this.connections, null, null, null);
        StepResult first = executor.start(call(task, Map.of())).block();
        assertThat(first).isInstanceOfSatisfying(StepResult.Pending.class, p -> assertThat(p.progress()).isEqualTo("check 1: HTTP 200, condition not met"));
        this.answers.put("GET /status", "200|{\"ready\": true}");
        assertThat(executor.start(call(task, ((StepResult.Pending) first).state())).block())
                .isInstanceOfSatisfying(StepResult.Done.class, d -> assertThat(d.progress()).isEqualTo("condition met at check 2"));
    }

    @Test
    @DisplayName("une valeur amont ne réécrit ni le chemin ni le JSON d'un appel ; | raw et | json restent explicites")
    void templatedValuesAreEscaped() {
        this.answers.put("POST /users/../admin/keys?x=", "200|{}");
        HttpTask task = new HttpTask();
        task.setName("api");
        task.setConnectionId("c-1");
        task.setMethod("POST");
        task.setPath("/users/{{ steps.extract.outputs.id }}");
        task.setBody("{\"q\": \"{{ steps.extract.outputs.id }}\", \"raw\": {{ steps.extract.outputs.n | json }}}");
        StepCall call = new StepCall(call(task, Map.of()).tenant(), call(task, Map.of()).workflow(), call(task, Map.of()).run(), task,
                call(task, Map.of()).step(), Map.of(), new WorkflowCondition.Context(Map.of("extract", new WorkflowCondition.Outcome("succeeded",
                Map.of("id", "../admin/keys?x=", "n", 3), null)), Map.of()), Instant.now());
        assertThat(new HttpStepExecutor(this.http, this.connections).start(call).block()).isInstanceOf(StepResult.Done.class);
        assertThat(this.seen.getFirst()).isEqualTo("POST /users/..%2Fadmin%2Fkeys%3Fx%3D Bearer s3cr3t {\"q\": \"../admin/keys?x=\", \"raw\": 3}");

        task.setPath("/users/x");
        task.setBody("{\"q\": \"{{ steps.extract.outputs.id }}\"}");
        StepCall quote = new StepCall(call.tenant(), call.workflow(), call.run(), task, call.step(), Map.of(),
                new WorkflowCondition.Context(Map.of("extract", new WorkflowCondition.Outcome("succeeded",
                        Map.of("id", "a\", \"admin\": true, \"b\": \""), null)), Map.of()), Instant.now());
        this.answers.put("POST /users/x", "200|{}");
        new HttpStepExecutor(this.http, this.connections).start(quote).block();
        assertThat(this.seen.get(1)).endsWith("{\"q\": \"a\\\", \\\"admin\\\": true, \\\"b\\\": \\\"\"}");
    }

    @Test
    @DisplayName("sorties : les valeurs des clés de secret sont caviardées, à toute profondeur")
    void outputsAreRedacted() {
        Object redacted = WorkflowHttp.redact(Map.of("body", Map.of("access_token", "eyJ…", "token_type", "bearer", "expires_in", 3600,
                "items", List.of(Map.of("api_key", "k", "name", "x")))));
        assertThat(redacted).isEqualTo(Map.of("body", Map.of("access_token", "***", "token_type", "***", "expires_in", 3600,
                "items", List.of(Map.of("api_key", "***", "name", "x")))));
    }

    @Test
    @DisplayName("DNS épinglé : une adresse interne résolue est refusée AVANT toute connexion ; une URL brute hors 80/443 aussi")
    void resolvedAddressesArePinnedAndChecked() {
        WorkflowHttp pinned = new WorkflowHttp();
        pinned.setResolver(host -> new java.net.InetAddress[]{java.net.InetAddress.getByName("10.1.2.3")});
        HttpTask viaConnection = new HttpTask();
        viaConnection.setName("api");
        viaConnection.setConnectionId("c-1");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> new HttpStepExecutor(pinned, this.connections).start(call(viaConnection, Map.of())).block())
                .hasMessageContaining("destination refused");
        pinned.setAllowedCidrs("10.1.0.0/16");
        pinned.setResolver(host -> new java.net.InetAddress[]{java.net.InetAddress.getByName("10.1.2.3"), java.net.InetAddress.getByName("169.254.169.254")});
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> new HttpStepExecutor(pinned, this.connections).start(call(viaConnection, Map.of())).block())
                .as("une seule adresse interdite parmi celles résolues suffit").hasMessageContaining("destination refused");

        HttpTask raw = new HttpTask();
        raw.setName("api");
        raw.setUrl("https://api.example.org:8443/x");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> new HttpStepExecutor(new WorkflowHttp(), this.connections).start(call(raw, Map.of())).block())
                .hasMessageContaining("ports 80 and 443");
        assertThat(this.seen).isEmpty();
    }
}
