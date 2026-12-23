package graal.systems.app.context;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Metadata;
import graal.systems.core.SystemAuthentications;
import graal.systems.core.Tenant;
import graal.systems.system.Event;
import graal.systems.system.port.EventManagerInputPort;
import graal.systems.system.port.TenantManagerInputPort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.EntityExchangeResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Lineage, quality and catalog end to end in the real context (lot L07: F5.5, F2.5, F5.3):
 * the end event of a run carries the artifacts that the scheduler reread from the log
 * ({@code GRAAL_OPENLINEAGE}, {@code GRAAL_QUALITY_REPORT}) — exactly the call of
 * {@code RunEventWatcher}, under the system identity — then the API serves the datasets, the graph (columns
 * included), the events and the report of the run, and the catalog finds the written table, quality
 * badge included. Refusals: without permission, another tenant.
 */
class LineageContextTest extends FullContextTest {

    static final String TENANT_A = FullContext.TENANT_A;
    static final String TENANT_B = FullContext.TENANT_B;
    static final String SOURCE_NS = "postgres://db.example.com:5432";
    static final String SOURCE = "ventes.public.orders";
    static final String TARGET_NS = "s3://energie-demo";

    private final ObjectMapper json = new ObjectMapper();
    private String project;
    private String job;
    private String run;
    private String target;

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        this.project = "c7l7-lin-project-" + suffix;
        this.job = "c7l7-lin-job-" + suffix;
        this.run = "c7l7-lin-run-" + suffix;
        this.target = "curated/orders_by_region_" + suffix;
        FullContext.sql(
                "insert into s_system.project(id, tenant_id, name, description, scope, created, updated, locked, favorite, badge, owner) values "
                        + "('" + this.project + "', '" + TENANT_A + "', 'Lineage project', 'l07', 'user', now(), now(), false, false, '#0a0a0a', 'c7-user-a')",
                "insert into s_system.job(id, identity_id, scope, tenant_id, project_id, created, description, max_retries, metadata, labels, "
                        + "name, notifications, libraries, secrets, options, parameters, schedule, timeout_seconds, updated, owner, is_continuous) values "
                        + "('" + this.job + "', '" + FullContext.IDENTITY_A + "', 'user', '" + TENANT_A + "', '" + this.project + "', now(), 'lineage', 0, '{}', '{}', "
                        + "'agregation-ventes', '{}', '[]', '[]', '{\"type\":\"bash\"}', '[]', null, 0, now(), 'c7-user-a', false)",
                "insert into s_system.run(id, tenant_id, project_id, job_id, infrastructure_id, device_id, created, description, "
                        + "is_continuous, metadata, name, owner, status, parameters, updated) values "
                        + "('" + this.run + "', '" + TENANT_A + "', '" + this.project + "', '" + this.job + "', null, null, "
                        + "now(), 'run', false, '{}', 'run', 'c7-user-a', 'running', '[]', now())");
    }

    private Map<String, Object> runEvent() {
        Map<String, Object> source = Map.of("namespace", SOURCE_NS, "name", SOURCE, "facets", Map.of("schema", Map.of("fields", List.of(
                Map.of("name", "id", "type", "int64"), Map.of("name", "amount", "type", "double"), Map.of("name", "region", "type", "str")))));
        Map<String, Object> output = Map.of("namespace", TARGET_NS, "name", this.target, "facets", Map.of(
                "schema", Map.of("fields", List.of(Map.of("name", "region", "type", "str"), Map.of("name", "total", "type", "double"))),
                "columnLineage", Map.of("fields", Map.of(
                        "region", Map.of("inputFields", List.of(Map.of("namespace", SOURCE_NS, "name", SOURCE, "field", "region",
                                "transformations", List.of(Map.of("type", "DIRECT", "subtype", "IDENTITY"))))),
                        "total", Map.of("inputFields", List.of(Map.of("namespace", SOURCE_NS, "name", SOURCE, "field", "amount",
                                "transformations", List.of(Map.of("type", "DIRECT", "subtype", "AGGREGATION")))))))));
        return Map.of("eventType", "COMPLETE", "eventTime", Instant.now().toString(), "producer", "https://graal.systems/lowcode",
                "run", Map.of("runId", "ignored-by-the-platform"), "job", Map.of("namespace", "other-tenant", "name", "forged"),
                "inputs", List.of(source), "outputs", List.of(output));
    }

    /** The end event, as {@code RunEventWatcher} hands it to the domain (system identity). */
    private void finishRun() {
        finishRun(Map.of(
                "openlineage", List.of(runEvent()),
                "quality", Map.of("version", 1, "status", "warning", "checks", List.of(
                        Map.of("task_id", "q", "check", "not_null", "column", "region", "severity", "warning", "status", "failed",
                                "observed", Map.of("nulls", 2), "message", "2 null values")))));
    }

    /** The end of the run with these artifacts ({@code null}: a run that printed nothing, a customer image). */
    private void finishRun(Map<String, Object> artifacts) {
        Event event = new Event();
        event.setTenantId(TENANT_A);
        event.setObjectType("run");
        event.setObjectId(this.run);
        event.setType("complete");
        event.setMessage("Done!");
        event.setAt(Instant.now());
        Metadata metadata = new Metadata();
        metadata.set("project_id", this.project);
        metadata.set("job_id", this.job);
        metadata.set("status", "complete");
        if (artifacts != null) {
            metadata.set("artifacts", artifacts);
        }
        event.setMetadata(metadata);
        Tenant tenant = this.context.getBean(TenantManagerInputPort.class).findTenantById(TENANT_A).block(Duration.ofSeconds(30));
        SystemAuthentications.runAsSystem(this.context.getBean(EventManagerInputPort.class).createEventForObjectTypeAndId(tenant, event),
                TENANT_A, FullContext.ISSUER_ORIGIN).block(Duration.ofSeconds(60));
    }

    private EntityExchangeResult<String> get(String uri, String token, String tenant) {
        return this.client.method(HttpMethod.GET).uri("/api/v1" + uri)
                .header("Authorization", "Bearer " + token).header("X-Tenant", tenant).accept(MediaType.ALL)
                .exchange().expectBody(String.class).returnResult();
    }

    private JsonNode body(EntityExchangeResult<String> r) {
        return this.json.readTree(r.getResponseBody() == null ? "null" : r.getResponseBody());
    }

    private static String alice() {
        return FullContext.userToken(FullContext.REALM_A, "sub-a");
    }

    private static String carole() {
        return FullContext.userToken(FullContext.REALM_A, "sub-c");
    }

    /** The value as is: {@code WebTestClient#uri(String)} encodes the template itself. */
    private static String q(String value) {
        return value;
    }

    @Test
    @DisplayName("end of run → datasets, column-by-column graph, run events and report, catalog with quality badge")
    void aFinishedRunFeedsLineageQualityAndCatalog() {
        finishRun();

        EntityExchangeResult<String> datasets = get("/lineage/datasets?search=" + q(this.target), alice(), TENANT_A);
        assertThat(datasets.getStatus().value()).as(datasets.getResponseBody()).isEqualTo(200);
        JsonNode written = body(datasets).get(0);
        assertThat(written.get("namespace").asString()).isEqualTo(TARGET_NS);
        assertThat(written.get("last_run_id").asString()).as("the identity comes from the platform").isEqualTo(this.run);
        assertThat(written.get("last_job_id").asString()).isEqualTo(this.job);
        assertThat(written.get("quality_status").asString()).isEqualTo("warning");
        assertThat(written.get("fields").findValuesAsString("name")).containsExactly("region", "total");

        EntityExchangeResult<String> graph = get("/lineage/graph?namespace=" + q(TARGET_NS) + "&name=" + q(this.target), alice(), TENANT_A);
        assertThat(graph.getStatus().value()).as(graph.getResponseBody()).isEqualTo(200);
        JsonNode g = body(graph);
        assertThat(g.get("nodes").findValuesAsString("kind")).containsExactlyInAnyOrder("dataset", "dataset", "job");
        assertThat(g.get("nodes").findValuesAsString("name")).contains(SOURCE, this.target, "agregation-ventes");
        assertThat(g.get("edges").size()).isEqualTo(2);
        assertThat(g.get("columns").size()).isEqualTo(2);
        boolean aggregated = false;
        for (JsonNode c : g.get("columns")) {
            if ("total".equals(c.get("to_field").asString())) {
                assertThat(c.get("from_field").asString()).isEqualTo("amount");
                assertThat(c.get("transformation").asString()).isEqualTo("AGGREGATION");
                aggregated = true;
            }
        }
        assertThat(aggregated).isTrue();

        EntityExchangeResult<String> events = get("/jobs/" + this.job + "/runs/" + this.run + "/lineage", alice(), TENANT_A);
        assertThat(events.getStatus().value()).as(events.getResponseBody()).isEqualTo(200);
        assertThat(body(events).size()).isEqualTo(1);
        EntityExchangeResult<String> quality = get("/jobs/" + this.job + "/runs/" + this.run + "/quality", alice(), TENANT_A);
        assertThat(quality.getStatus().value()).as(quality.getResponseBody()).isEqualTo(200);
        assertThat(body(quality).get("status").asString()).isEqualTo("warning");
        assertThat(body(quality).get("report").get("checks").get(0).get("check").asString()).isEqualTo("not_null");

        EntityExchangeResult<String> search = get("/tables?search=" + q(this.target.substring("curated/".length())), alice(), TENANT_A);
        assertThat(search.getStatus().value()).as(search.getResponseBody()).isEqualTo(200);
        JsonNode table = body(search).get(0);
        assertThat(table.get("layer").asString()).isEqualTo("lineage");
        assertThat(table.get("database").asString()).isEqualTo(TARGET_NS);
        assertThat(table.get("quality_status").asString()).isEqualTo("warning");
        EntityExchangeResult<String> byField = get("/tables?search=total", alice(), TENANT_A);
        assertThat(body(byField).findValuesAsString("table")).contains(this.target);

        // The end of a run replayed doubles nothing.
        finishRun();
        assertThat(body(get("/lineage/graph?namespace=" + q(TARGET_NS) + "&name=" + q(this.target), alice(), TENANT_A)).get("columns").size())
                .isEqualTo(2);
    }

    @Test
    @DisplayName("run that declares nothing (docker job): the platform's START and COMPLETE in the run events, no dataset")
    void aRunThatDeclaresNothingGetsOnlyThePlatformPair() {
        int before = body(get("/lineage/datasets?limit=500", alice(), TENANT_A)).size();
        finishRun(null);

        EntityExchangeResult<String> events = get("/jobs/" + this.job + "/runs/" + this.run + "/lineage", alice(), TENANT_A);
        assertThat(events.getStatus().value()).as(events.getResponseBody()).isEqualTo(200);
        JsonNode list = body(events);
        assertThat(list.size()).isEqualTo(2);
        assertThat(list.get(0).get("eventType").asString()).isEqualTo("START");
        assertThat(list.get(1).get("eventType").asString()).isEqualTo("COMPLETE");
        for (JsonNode e : list) {
            assertThat(e.get("producer").asString()).isEqualTo("https://graal.systems/api");
            assertThat(e.get("job").get("namespace").asString()).isEqualTo(TENANT_A);
            assertThat(e.get("job").get("name").asString()).isEqualTo(this.job);
            assertThat(e.get("inputs").size()).isZero();
            assertThat(e.get("outputs").size()).isZero();
        }
        assertThat(body(get("/lineage/datasets?limit=500", alice(), TENANT_A)).size()).as("no dataset made up").isEqualTo(before);

        // the replayed end writes nothing more
        finishRun(null);
        assertThat(body(get("/jobs/" + this.job + "/runs/" + this.run + "/lineage", alice(), TENANT_A)).size()).isEqualTo(2);
    }

    @Test
    @DisplayName("dbt run: one event per model beyond the old limit (20), each model and its source on the Lineage page")
    void aDbtRunWithManyModelsFeedsEveryDataset() {
        String ns = "postgres://c360-analytics-graal.graal-run.svc:5432";
        String suffix = this.run.substring(this.run.length() - 8);
        List<Object> events = new java.util.ArrayList<>();
        for (int i = 0; i < 30; i++) {
            events.add(Map.of("eventType", "COMPLETE", "eventTime", Instant.now().toString(), "producer", "https://graal.systems/runtime/dbt",
                    "run", Map.of("runId", UUID.randomUUID().toString()), "job", Map.of("namespace", TENANT_A, "name", "analytics.marts.c360.m" + i),
                    "inputs", List.of(Map.of("namespace", ns, "name", "analytics.raw.orders_" + suffix)),
                    "outputs", List.of(Map.of("namespace", ns, "name", "analytics.marts.m" + i + "_" + suffix))));
        }
        finishRun(Map.of("openlineage", events));

        JsonNode datasets = body(get("/lineage/datasets?limit=500&search=" + q(suffix), alice(), TENANT_A));
        assertThat(datasets.size()).isEqualTo(31);
        assertThat(datasets.findValuesAsString("namespace")).containsOnly(ns);
        assertThat(body(get("/jobs/" + this.job + "/runs/" + this.run + "/lineage", alice(), TENANT_A)).size()).isEqualTo(30);
        JsonNode graph = body(get("/lineage/graph?namespace=" + q(ns) + "&name=" + q("analytics.raw.orders_" + suffix), alice(), TENANT_A));
        assertThat(graph.get("nodes").findValuesAsString("name")).contains("agregation-ventes", "analytics.marts.m29_" + suffix);
    }

    @Test
    @DisplayName("permissions: without /catalog/read 403; report of a run without permission on the run refused; search filtered; another tenant refused")
    void rights() {
        finishRun();
        assertThat(get("/lineage/datasets", carole(), TENANT_A).getStatus().value()).isEqualTo(403);
        assertThat(get("/lineage/graph?namespace=" + q(TARGET_NS) + "&name=" + q(this.target), carole(), TENANT_A).getStatus().value()).isEqualTo(403);
        assertThat(get("/jobs/" + this.job + "/runs/" + this.run + "/quality", carole(), TENANT_A).getStatus().value()).isIn(403, 404);
        EntityExchangeResult<String> search = get("/tables?search=" + q(this.target), carole(), TENANT_A);
        assertThat(search.getStatus().value()).isEqualTo(200);
        assertThat(body(search).size()).as("the search reveals nothing more than browsing does").isZero();
        String bob = FullContext.userToken(FullContext.REALM_B, "sub-b");
        assertThat(get("/lineage/datasets", bob, TENANT_A).getStatus().value()).isIn(401, 403);
        EntityExchangeResult<String> other = get("/lineage/datasets?search=" + q(this.target), bob, TENANT_B);
        assertThat(other.getStatus().value()).isEqualTo(200);
        assertThat(body(other).size()).as("another tenant does not see these datasets").isZero();
        assertThat(get("/lineage/graph?namespace=x&name=y", alice(), TENANT_A).getStatus().value()).isEqualTo(404);
    }
}
