package graal.systems.app.audit;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.app.context.FullContext;
import graal.systems.app.context.FullContextTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.EntityExchangeResult;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import reactor.core.publisher.Mono;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The audit log of ACTIONS (R2.4) on the <strong>real</strong> context: security chain,
 * RBAC in the database, routers, Liquibase migrations (including {@code iam-updates-0.8}) on a throwaway
 * PostgreSQL. Nothing is simulated apart from the Keycloak JWKS ({@link FullContext}).
 *
 * <p>Since 2026-10-10 (F8.10), the response WAITS for its row: once the response is received, the row
 * is in the database ({@link #immediately}). {@link #rowsWhere} remains for the cases where nothing is
 * awaited.</p>
 */
class AuditActionContextTest extends FullContextTest {

    static final String TENANT_A = FullContext.TENANT_A;
    static final String TENANT_B = FullContext.TENANT_B;
    static final String REALM_A = FullContext.REALM_A;
    static final String REALM_B = FullContext.REALM_B;

    /** The Keycloak client of the MCP agent ("graal Application", GRAAL_KEYCLOAK_AGENT_CLIENT_ID). */
    static final String AGENT = "agent-mcp";

    static final MediaType AUDIT = MediaType.parseMediaType("application/vnd.graal.systems.v1.auditaction+json");

    @Autowired
    AuditActionWebFilter filter;

    /** The response header that carries the request identifier — the one the audit row keeps. */
    static final String REQUEST_ID = graal.systems.app.telemetry.RequestIdWebFilter.HEADER;

    /**
     * The request identifier, read from the RESPONSE ({@code X-Request-Id}, the traceId). Since
     * 2026-10-19, the identifier supplied by the caller is no longer reused: it can no longer serve as a marker.
     */
    static String requestId(org.springframework.test.web.reactive.server.WebTestClient.ResponseSpec response) {
        String id = response.returnResult(byte[].class).getResponseHeaders().getFirst(REQUEST_ID);
        assertThat(id).as("response header %s", REQUEST_ID).isNotBlank();
        return id;
    }

    @BeforeEach
    void twoTenants() {
        FullContext.seedTwoTenants();
    }

    @Test
    @DisplayName("a write refused by RBAC leaves a DENIED entry, with the required permission and the CLIENT type")
    void aDeniedWriteByAnAgentIsRecorded() {
        String marker = requestId(this.client.post().uri("/api/v1/projects")
                .header("Authorization", "Bearer " + FullContext.clientToken(REALM_A, AGENT))
                .header("X-Tenant", TENANT_A)
                .contentType(MediaType.parseMediaType("application/vnd.graal.systems.v1.project+json"))
                .accept(MediaType.ALL)
                .bodyValue(Map.of("name", "refuse", "description", "refuse"))
                .exchange()
                .expectStatus().isEqualTo(HttpStatus.FORBIDDEN));

        Map<String, String> row = single("request_id = '" + marker + "'");
        assertThat(row).containsEntry("tenant_id", TENANT_A)
                .containsEntry("principal_type", "CLIENT")
                .containsEntry("principal_id", AGENT)
                .containsEntry("azp", AGENT)
                .containsEntry("method", "POST")
                .containsEntry("path", "/api/v1/projects")
                .containsEntry("operation_id", "createProject")
                .containsEntry("result", "DENIED")
                .containsEntry("http_status", "403")
                // The permission that RBAC required, not a deduction from the path.
                .containsEntry("action", "/project/create")
                .containsEntry("resource_type", "tenant")
                .containsEntry("resource_id", TENANT_A);
    }

    @Test
    @DisplayName("F8.10: a refused READ leaves a DENIED entry; an authorized read, a READ ALLOWED entry")
    void readsAreRecorded() {
        String denied = requestId(this.client.get().uri("/api/v1/projects/c7-project-a")
                .header("Authorization", "Bearer " + FullContext.userToken(REALM_A, "sub-c"))
                .header("X-Tenant", TENANT_A)
                .accept(MediaType.ALL)
                .exchange()
                .expectStatus().isEqualTo(HttpStatus.FORBIDDEN));
        Map<String, String> row = single("request_id = '" + denied + "'");
        assertThat(row).containsEntry("principal_type", "USER")
                .containsEntry("principal_id", "c7-user-c")
                .containsEntry("principal_name", "carole")
                .containsEntry("azp", FullContext.UI_CLIENT)
                .containsEntry("result", "DENIED")
                .containsEntry("method", "GET")
                .containsEntry("action", "/project/read")
                .containsEntry("project_id", "c7-project-a")
                .containsEntry("actor", "HUMAN")
                .containsEntry("kind", "READ");

        String allowed = requestId(this.client.get().uri("/api/v1/projects/c7-project-a")
                .header("Authorization", "Bearer " + FullContext.userToken(REALM_A, "sub-a"))
                .header("X-Tenant", TENANT_A)
                .accept(MediaType.ALL)
                .exchange()
                .expectStatus().isOk());
        // The response has left: the row is ALREADY in the database, without waiting.
        assertThat(immediately("request_id = '" + allowed + "'")).singleElement()
                .satisfies(line -> assertThat(line)
                        .containsEntry("result", "ALLOWED")
                        .containsEntry("http_status", "200")
                        .containsEntry("kind", "READ")
                        .containsEntry("actor", "HUMAN")
                        .containsEntry("action", "/project/read")
                        .containsEntry("project_id", "c7-project-a"));
    }

    @Test
    @DisplayName("F8.10: under load (200 concurrent writes and reads), every response has its entry, no loss")
    void nothingIsLostUnderLoad() {
        List<String> ids = new java.util.concurrent.CopyOnWriteArrayList<>();
        String user = FullContext.userToken(REALM_A, "sub-a");
        String agent = FullContext.clientToken(REALM_A, AGENT);
        long lostBefore = this.filter.lostCount();
        int n = 200;
        int concurrency = 48;
        // The client's BLOCKING calls on a scheduler OF THEIR OWN, never on boundedElastic():
        // the server is in the same JVM and makes its own blocking calls there (Blocking.call).
        // boundedElastic caps at 10 threads per core — 40 in CI (4 CPUs): the 48 calls of the test
        // occupied the 40 threads waiting for responses that the server could no longer
        // compute, for lack of a thread. No response in 30 s (graal-api-d9fhq, 2026-10-15); green on
        // a 24-core workstation (240 threads). An artifact of the harness, not of the product: in production,
        // clients do not share graal-api's threads.
        reactor.core.scheduler.Scheduler clients = reactor.core.scheduler.Schedulers.newBoundedElastic(
                concurrency, Integer.MAX_VALUE, "audit-charge-client");
        try {
            reactor.core.publisher.Flux.range(0, n)
                    .flatMap(i -> {
                        boolean write = i % 2 == 0;
                        org.springframework.test.web.reactive.server.WebTestClient.RequestHeadersSpec<?> spec = write
                                ? this.client.patch().uri("/api/v1/jobs/c7-job-unknown-" + i)
                                .contentType(MediaType.parseMediaType("application/json-patch+json"))
                                .bodyValue(List.of(Map.of("op", "replace", "path", "/description", "value", "x")))
                                : this.client.get().uri("/api/v1/projects/c7-project-a");
                        return Mono.fromCallable(() -> {
                                    var result = spec
                                            .header("Authorization", "Bearer " + (i % 3 == 0 ? agent : user))
                                            .header("X-Tenant", TENANT_A)
                                            .accept(MediaType.ALL)
                                            .exchange()
                                            .returnResult(byte[].class);
                                    ids.add(result.getResponseHeaders().getFirst(REQUEST_ID));
                                    return result.getStatus();
                                })
                                .subscribeOn(clients);
                    }, concurrency)
                    .blockLast();
        } finally {
            clients.dispose();
        }
        // All responses are returned: all rows are there, without waiting.
        // One identifier per request (the traceId of each), all distinct.
        assertThat(ids).hasSize(n).doesNotContainNull().doesNotHaveDuplicates();
        String in = "request_id in ('" + String.join("','", ids) + "')";
        assertThat(immediately(in)).hasSize(n);
        assertThat(this.filter.lostCount() - lostBefore).as("lines lost").isZero();
        assertThat(FullContext.queryString("select count(*) from s_iam.audit_action where " + in + " and actor = 'AGENT'"))
                .isEqualTo(String.valueOf((n + 2) / 3));
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("F8.10: CSV and JSON export, actor and nature filters, reserved for /tenant/admin or /audit/read")
    void theTrailIsExported() {
        String principal = "c7-export-" + UUID.randomUUID();
        FullContext.sql("insert into s_iam.audit_action(id, tenant_id, created, principal_type, principal_id, principal_name, action, method, path, result, http_status, actor, kind) values "
                + "('" + UUID.randomUUID() + "', '" + TENANT_A + "', timestamp '2026-03-01 10:00:00', 'USER', '" + principal + "', '=HYPERLINK(\"x\")', '/job/create', 'POST', '/api/v1/a,b', 'ALLOWED', 201, 'HUMAN', 'WRITE'), "
                + "('" + UUID.randomUUID() + "', '" + TENANT_A + "', timestamp '2026-03-01 10:00:01', 'CLIENT', '" + principal + "', 'agent', '/project/read', 'GET', '/api/v1/projects', 'ALLOWED', 200, 'AGENT', 'READ'), "
                // A row from BEFORE the actor/kind column: deduced (CLIENT -> AGENT, GET -> READ).
                + "('" + UUID.randomUUID() + "', '" + TENANT_A + "', timestamp '2026-03-01 10:00:02', 'CLIENT', '" + principal + "', 'old', '/project/read', 'GET', '/api/v1/projects', 'ALLOWED', 200, null, null), "
                + "('" + UUID.randomUUID() + "', '" + TENANT_B + "', timestamp '2026-03-01 10:00:00', 'USER', '" + principal + "', 'b', '/job/create', 'POST', '/api/v1/x', 'ALLOWED', 201, 'HUMAN', 'WRITE')");
        String admin = FullContext.userToken(REALM_A, "sub-a");

        assertThat(count(admin, TENANT_A, "principal_id=" + principal + "&actor=agent")).isEqualTo(2);
        assertThat(count(admin, TENANT_A, "principal_id=" + principal + "&actor=HUMAN")).isEqualTo(1);
        assertThat(count(admin, TENANT_A, "principal_id=" + principal + "&kind=read")).isEqualTo(2);

        EntityExchangeResult<byte[]> csv = this.client.get().uri("/api/v1/audit/actions/export?format=csv&principal_id=" + principal)
                .header("Authorization", "Bearer " + admin).header("X-Tenant", TENANT_A)
                .exchange().expectStatus().isOk()
                .expectHeader().contentTypeCompatibleWith(MediaType.parseMediaType("text/csv"))
                .expectHeader().value("Content-Disposition", value -> assertThat(value).startsWith("attachment; filename=\"audit-"))
                .expectBody().returnResult();
        String[] lines = new String(csv.getResponseBodyContent(), java.nio.charset.StandardCharsets.UTF_8).split("\r\n");
        assertThat(lines).hasSize(4);
        assertThat(lines[0]).startsWith("created,actor,kind,principal_type,principal_id,principal_name");
        // From the most recent to the oldest; the row from before the column is deduced.
        assertThat(lines[1]).contains(",AGENT,READ,CLIENT,").contains(",old,");
        // Formula neutralized by an apostrophe, comma between quotes.
        assertThat(lines[3]).contains("\"'=HYPERLINK(\"\"x\"\")\"").contains("\"/api/v1/a,b\"");

        List<?> json = this.client.get().uri("/api/v1/audit/actions/export?principal_id=" + principal + "&kind=WRITE")
                .header("Authorization", "Bearer " + admin).header("X-Tenant", TENANT_A).accept(MediaType.APPLICATION_JSON)
                .exchange().expectStatus().isOk()
                .expectBody(List.class).returnResult().getResponseBody();
        assertThat(json).singleElement().satisfies(line -> assertThat((Map<String, Object>) line)
                .containsEntry("actor", "HUMAN").containsEntry("kind", "WRITE").containsEntry("tenant_id", TENANT_A));

        // Accept text/csv without format: CSV.
        this.client.get().uri("/api/v1/audit/actions/export?principal_id=" + principal)
                .header("Authorization", "Bearer " + admin).header("X-Tenant", TENANT_A).accept(MediaType.parseMediaType("text/csv"))
                .exchange().expectStatus().isOk()
                .expectHeader().contentTypeCompatibleWith(MediaType.parseMediaType("text/csv"));
        // Unknown format: explicit 400.
        this.client.get().uri("/api/v1/audit/actions/export?format=xml")
                .header("Authorization", "Bearer " + admin).header("X-Tenant", TENANT_A)
                .exchange().expectStatus().isEqualTo(HttpStatus.BAD_REQUEST)
                .expectBody().jsonPath("$.code").isEqualTo("WRONG_TYPE_PARAMETER");
        // Without permission: 403 BEFORE the first row (never a truncated 200).
        this.client.get().uri("/api/v1/audit/actions/export?format=csv")
                .header("Authorization", "Bearer " + FullContext.userToken(REALM_A, "sub-c")).header("X-Tenant", TENANT_A)
                .exchange().expectStatus().isEqualTo(HttpStatus.FORBIDDEN)
                .expectBody().jsonPath("$.code").isEqualTo("UNAUTHORIZED");
        this.client.get().uri("/api/v1/audit/actions/export")
                .header("Authorization", "Bearer " + FullContext.clientToken(REALM_A, AGENT)).header("X-Tenant", TENANT_A)
                .exchange().expectStatus().isEqualTo(HttpStatus.FORBIDDEN);
    }

    /**
     * The write operations that the MCP tools call (web/apps/mcp/src/tools/write.ts:
     * upload_code, create_job, run_job, schedule_job, and the notification that follows each
     * successful write), presented with the agent's machine token: each leaves a row
     * {@code principal_type = CLIENT}, authorized or not.
     */
    @Test
    @DisplayName("every write operation of the MCP tools leaves a principal_type=CLIENT entry")
    void everyMcpWriteOperationLeavesAClientLine() {
        String agent = FullContext.clientToken(REALM_A, AGENT);
        record Call(String method, String uri, String contentType, String operationId, Object body) {
        }
        List<Call> calls = List.of(
                new Call("POST", "/api/v1/projects/c7-project-a/jobs", "application/vnd.graal.systems.v1.job+json",
                        "createJobForProject", Map.of("name", "job de l'agent", "type", "bash")),
                new Call("POST", "/api/v1/jobs/c7-job-unknown/runs", "application/vnd.graal.systems.v1.run+json",
                        "createRunForJob", Map.of()),
                new Call("PATCH", "/api/v1/jobs/c7-job-unknown", "application/json-patch+json",
                        "updateJob", List.of(Map.of("op", "add", "path", "/schedule", "value", "0 6 * * *"))),
                new Call("POST", "/api/v1/notifications", "application/vnd.graal.systems.v1.notification+json",
                        "sendNotification", Map.of("title", "agent", "message", "done")));
        for (Call call : calls) {
            String marker = requestId(this.client.method(org.springframework.http.HttpMethod.valueOf(call.method())).uri(call.uri())
                    .header("Authorization", "Bearer " + agent)
                    .header("X-Tenant", TENANT_A)
                    .contentType(MediaType.parseMediaType(call.contentType()))
                    .accept(MediaType.ALL)
                    .bodyValue(call.body())
                    .exchange());
            Map<String, String> row = single("request_id = '" + marker + "'");
            assertThat(row).as(call.operationId())
                    .containsEntry("principal_type", "CLIENT")
                    .containsEntry("principal_id", AGENT)
                    .containsEntry("method", call.method())
                    .containsEntry("operation_id", call.operationId());
        }
        // upload_code : POST /libraries, en multipart.
        org.springframework.http.client.MultipartBodyBuilder multipart = new org.springframework.http.client.MultipartBodyBuilder();
        multipart.part("file", new org.springframework.core.io.ByteArrayResource("print('ok')".getBytes()) {
            @Override
            public String getFilename() {
                return "main.py";
            }
        });
        String marker = requestId(this.client.post().uri("/api/v1/libraries")
                .header("Authorization", "Bearer " + agent)
                .header("X-Tenant", TENANT_A)
                .contentType(MediaType.MULTIPART_FORM_DATA)
                .accept(MediaType.ALL)
                .bodyValue(multipart.build())
                .exchange());
        assertThat(single("request_id = '" + marker + "'"))
                .containsEntry("principal_type", "CLIENT")
                .containsEntry("operation_id", "uploadLibrary");
        assertThat(this.filter.lostCount()).as("no entry lost").isZero();
    }

    @Test
    @DisplayName("an AUTHORIZED write by an agent: ALLOWED, success status, id of the created resource")
    void anAllowedWriteByAnAgentIsRecordedWithTheCreatedId() {
        FullContext.sql("insert into s_iam.role_assignment(id, tenant_id, role_id, principal_id, principal_type, resource_id, resource_type, created, updated) values "
                + "('c7-ra-agent-a', '" + TENANT_A + "', '0000-0000-0000-0001', 'agent-createur', 'client', '" + TENANT_A + "', 'tenant', now(), now()) "
                + "on conflict do nothing");
        EntityExchangeResult<byte[]> result = this.client.post().uri("/api/v1/projects")
                .header("Authorization", "Bearer " + FullContext.clientToken(REALM_A, "agent-createur"))
                .header("X-Tenant", TENANT_A)
                .contentType(MediaType.parseMediaType("application/vnd.graal.systems.v1.project+json"))
                .accept(MediaType.ALL)
                .bodyValue(Map.of("name", "created by an agent", "description", "authorized", "owner", "c7-user-a"))
                .exchange()
                .expectBody().returnResult();
        assertThat(result.getStatus().is2xxSuccessful()).as("creation: %s", new String(result.getResponseBodyContent() == null ? new byte[0] : result.getResponseBodyContent())).isTrue();
        String createdId = com.jayway.jsonpath.JsonPath.read(new String(result.getResponseBodyContent()), "$.id");
        String marker = result.getResponseHeaders().getFirst(REQUEST_ID);

        assertThat(single("request_id = '" + marker + "'"))
                .containsEntry("principal_type", "CLIENT")
                .containsEntry("principal_id", "agent-createur")
                .containsEntry("result", "ALLOWED")
                .containsEntry("http_status", String.valueOf(result.getStatus().value()))
                .containsEntry("action", "/project/create")
                .containsEntry("resource_type", "project")
                .containsEntry("resource_id", createdId)
                .containsEntry("project_id", createdId);
    }

    @Test
    @DisplayName("no sensitive data in the entry: no body, no query, no token; IP from X-Real-IP, never from X-Forwarded-For")
    void noSensitiveDataInTheLine() {
        String secret = "secret-value-" + UUID.randomUUID();
        String token = FullContext.userToken(REALM_A, "sub-a");
        String marker = requestId(this.client.post().uri("/api/v1/secrets?token=" + secret)
                .header("Authorization", "Bearer " + token)
                .header("X-Tenant", TENANT_A)
                .header("X-Real-IP", "203.0.113.7")
                .header("X-Forwarded-For", "6.6.6.6, 203.0.113.7")
                .contentType(MediaType.parseMediaType("application/vnd.graal.systems.v1.secret+json"))
                .accept(MediaType.ALL)
                .bodyValue(Map.of("name", "s", "data", secret, "password", secret))
                .exchange());

        Map<String, String> row = single("request_id = '" + marker + "'");
        assertThat(row).containsEntry("ip", "203.0.113.7").containsEntry("path", "/api/v1/secrets");
        for (Map.Entry<String, String> column : row.entrySet()) {
            String value = String.valueOf(column.getValue());
            assertThat(value).as("column %s", column.getKey())
                    .doesNotContain(secret)
                    .doesNotContain(token)
                    .doesNotContain("6.6.6.6");
        }
    }

    @Test
    @DisplayName("GET /audit/actions: cursor pagination, without duplicate or gap, from the newest to the oldest")
    void theTrailPagesByCursor() {
        String principal = "c7-pagination-" + UUID.randomUUID();
        List<String> inserted = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            String id = UUID.randomUUID().toString();
            inserted.add(id);
            FullContext.sql("insert into s_iam.audit_action(id, tenant_id, created, principal_type, principal_id, action, method, path, result, http_status) values "
                    + "('" + id + "', '" + TENANT_A + "', timestamp '2026-01-01 10:00:0" + i + "', 'CLIENT', '" + principal + "', '/job/create', 'POST', '/api/v1/x', 'ALLOWED', 201)");
        }
        // Two rows at the SAME instant: the id breaks the tie, the cursor must neither skip nor repeat.
        String twin = UUID.randomUUID().toString();
        inserted.add(twin);
        FullContext.sql("insert into s_iam.audit_action(id, tenant_id, created, principal_type, principal_id, action, method, path, result, http_status) values "
                + "('" + twin + "', '" + TENANT_A + "', timestamp '2026-01-01 10:00:04', 'CLIENT', '" + principal + "', '/job/create', 'POST', '/api/v1/x', 'ALLOWED', 201)");

        String admin = FullContext.userToken(REALM_A, "sub-a");
        List<String> seen = new ArrayList<>();
        String cursor = null;
        int pages = 0;
        do {
            String uri = "/api/v1/audit/actions?limit=2&principal_id=" + principal + (cursor == null ? "" : "&cursor=" + cursor);
            EntityExchangeResult<List> page = this.client.get().uri(uri)
                    .header("Authorization", "Bearer " + admin)
                    .header("X-Tenant", TENANT_A)
                    .accept(AUDIT)
                    .exchange()
                    .expectStatus().isOk()
                    .expectBody(List.class).returnResult();
            for (Object line : page.getResponseBody()) {
                seen.add(String.valueOf(((Map<?, ?>) line).get("id")));
            }
            cursor = page.getResponseHeaders().getFirst("X-Cursor");
            pages++;
        } while (cursor != null && pages < 10);

        assertThat(pages).isEqualTo(3);
        assertThat(seen).as("all entries, once each").hasSize(6).doesNotHaveDuplicates()
                .containsExactlyInAnyOrderElementsOf(inserted);
        // From the most recent to the oldest: the last one read is that of 10:00:00.
        assertThat(seen.getLast()).isEqualTo(inserted.getFirst());
    }

    @Test
    @DisplayName("GET /audit/actions: filters, and reserved for TENANT_ADMIN or /audit/read")
    void theTrailIsFilteredAndGuarded() {
        String principal = "c7-filter-" + UUID.randomUUID();
        FullContext.sql("insert into s_iam.audit_action(id, tenant_id, created, principal_type, principal_id, project_id, action, method, path, result, http_status) values "
                        + "('" + UUID.randomUUID() + "', '" + TENANT_A + "', timestamp '2026-02-01 10:00:00', 'CLIENT', '" + principal + "', 'p1', '/job/create', 'POST', '/api/v1/x', 'DENIED', 400), "
                        + "('" + UUID.randomUUID() + "', '" + TENANT_A + "', timestamp '2026-02-02 10:00:00', 'CLIENT', '" + principal + "', 'p2', '/run/create', 'POST', '/api/v1/y', 'ALLOWED', 201), "
                        // The same row in tenant B: never visible from A.
                        + "('" + UUID.randomUUID() + "', '" + TENANT_B + "', timestamp '2026-02-02 10:00:00', 'CLIENT', '" + principal + "', 'p2', '/run/create', 'POST', '/api/v1/y', 'ALLOWED', 201)");
        String admin = FullContext.userToken(REALM_A, "sub-a");

        assertThat(count(admin, TENANT_A, "principal_id=" + principal)).isEqualTo(2);
        assertThat(count(admin, TENANT_A, "principal_id=" + principal + "&result=denied")).isEqualTo(1);
        assertThat(count(admin, TENANT_A, "principal_id=" + principal + "&project_id=p2&action=/run/create")).isEqualTo(1);
        assertThat(count(admin, TENANT_A, "principal_id=" + principal + "&principal_type=USER")).isZero();
        assertThat(count(admin, TENANT_A, "principal_id=" + principal + "&from=2026-02-02T00:00:00Z")).isEqualTo(1);
        assertThat(count(admin, TENANT_A, "principal_id=" + principal + "&to=2026-02-02T00:00:00Z")).isEqualTo(1);

        // An unreadable filter or cursor: explicit 400, not 500.
        this.client.get().uri("/api/v1/audit/actions?cursor=not-a-cursor")
                .header("Authorization", "Bearer " + admin).header("X-Tenant", TENANT_A).accept(AUDIT)
                .exchange().expectStatus().isEqualTo(HttpStatus.BAD_REQUEST)
                .expectBody().jsonPath("$.code").isEqualTo("WRONG_TYPE_PARAMETER");
        this.client.get().uri("/api/v1/audit/actions?limit=0")
                .header("Authorization", "Bearer " + admin).header("X-Tenant", TENANT_A).accept(AUDIT)
                .exchange().expectStatus().isEqualTo(HttpStatus.BAD_REQUEST);

        // Without /tenant/admin or /audit/read: refused, 403 UNAUTHORIZED (debt 13; 400 before 2026-10-02).
        this.client.get().uri("/api/v1/audit/actions")
                .header("Authorization", "Bearer " + FullContext.userToken(REALM_A, "sub-c")).header("X-Tenant", TENANT_A).accept(AUDIT)
                .exchange().expectStatus().isEqualTo(HttpStatus.FORBIDDEN)
                .expectBody().jsonPath("$.code").isEqualTo("UNAUTHORIZED");
        this.client.get().uri("/api/v1/audit/actions")
                .header("Authorization", "Bearer " + FullContext.clientToken(REALM_A, AGENT)).header("X-Tenant", TENANT_A).accept(AUDIT)
                .exchange().expectStatus().isEqualTo(HttpStatus.FORBIDDEN);
        // The token of realm A does not read B's log.
        this.client.get().uri("/api/v1/audit/actions")
                .header("Authorization", "Bearer " + admin).header("X-Tenant", TENANT_B).accept(AUDIT)
                .exchange().expectStatus().value(status -> assertThat(status).isIn(400, 401));
    }

    @Test
    @DisplayName("the seeded Audit Reader role (/audit/read) is enough to read the log")
    void theAuditReaderRoleReadsTheTrail() {
        FullContext.sql("insert into s_iam.role_assignment(id, tenant_id, role_id, principal_id, principal_type, resource_id, resource_type, created, updated) values "
                + "('c7-ra-auditor', '" + TENANT_B + "', '0000-0000-0000-0050', 'auditor-b', 'client', '" + TENANT_B + "', 'tenant', now(), now()) "
                + "on conflict do nothing");
        this.client.get().uri("/api/v1/audit/actions")
                .header("Authorization", "Bearer " + FullContext.clientToken(REALM_B, "auditor-b")).header("X-Tenant", TENANT_B).accept(AUDIT)
                .exchange().expectStatus().isOk();
    }

    @Test
    @DisplayName("the table is append-only: UPDATE, DELETE and TRUNCATE refused by the database")
    void theTableIsAppendOnly() {
        String id = UUID.randomUUID().toString();
        FullContext.sql("insert into s_iam.audit_action(id, tenant_id, created, principal_type, action, method, path, result) values "
                + "('" + id + "', '" + TENANT_A + "', now(), 'USER', '/x/create', 'POST', '/api/v1/x', 'ALLOWED')");
        assertThatThrownBy(() -> FullContext.sql("update s_iam.audit_action set result = 'DENIED' where id = '" + id + "'"))
                .hasMessageContaining("est en ajout seul");
        assertThatThrownBy(() -> FullContext.sql("delete from s_iam.audit_action where id = '" + id + "'"))
                .hasMessageContaining("est en ajout seul");
        assertThatThrownBy(() -> FullContext.sql("truncate s_iam.audit_action"))
                .hasMessageContaining("est en ajout seul");
        assertThat(FullContext.queryString("select result from s_iam.audit_action where id = '" + id + "'")).isEqualTo("ALLOWED");
    }

    // --- tooling -----------------------------------------------------------------------------

    private int count(String token, String tenant, String query) {
        List<?> body = this.client.get().uri("/api/v1/audit/actions?" + query)
                .header("Authorization", "Bearer " + token).header("X-Tenant", tenant).accept(AUDIT)
                .exchange().expectStatus().isOk()
                .expectBody(List.class).returnResult().getResponseBody();
        return body == null ? 0 : body.size();
    }

    /** The rows that pass {@code where}, read ONCE, without waiting: the response waits for its row. */
    private static List<Map<String, String>> immediately(String where) {
        return select("select * from s_iam.audit_action where " + where);
    }

    /** The single row that passes {@code where}, awaited for at most 10 s. */
    private static Map<String, String> single(String where) {
        List<Map<String, String>> rows = rowsWhere(where, 1, 10_000);
        assertThat(rows).as("audit log rows where " + where).hasSize(1);
        return rows.getFirst();
    }

    /** The rows that pass {@code where}, reread until there are {@code expected} of them (or the timeout ends). */
    static List<Map<String, String>> rowsWhere(String where, int expected, long timeoutMillis) {
        long deadline = System.currentTimeMillis() + timeoutMillis;
        List<Map<String, String>> rows;
        do {
            rows = select("select * from s_iam.audit_action where " + where);
            if (expected > 0 && rows.size() >= expected) {
                return rows;
            }
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return rows;
            }
        } while (System.currentTimeMillis() < deadline);
        return rows;
    }

    private static List<Map<String, String>> select(String sql) {
        Map<String, String> settings = FullContext.properties();
        String url = settings.get("graal.liquibase.jdbc-url");
        try (Connection connection = DriverManager.getConnection(url, settings.get("spring.r2dbc.username"), settings.get("spring.r2dbc.password"));
             Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery(sql)) {
            List<Map<String, String>> rows = new ArrayList<>();
            ResultSetMetaData meta = rs.getMetaData();
            while (rs.next()) {
                Map<String, String> row = new LinkedHashMap<>();
                for (int i = 1; i <= meta.getColumnCount(); i++) {
                    row.put(meta.getColumnName(i), rs.getString(i));
                }
                rows.add(row);
            }
            return rows;
        } catch (java.sql.SQLException e) {
            throw new IllegalStateException(e);
        }
    }
}
