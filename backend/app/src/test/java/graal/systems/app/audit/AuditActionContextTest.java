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
 * Le journal d'audit des ACTIONS (R2.4) sur le <strong>vrai</strong> contexte : chaine de securite,
 * RBAC en base, routeurs, migrations Liquibase (dont {@code iam-updates-0.8}) sur un PostgreSQL
 * jetable. Rien n'est simule en dehors du JWKS de Keycloak ({@link FullContext}).
 *
 * <p>Depuis le 2026-10-10 (F8.10), la reponse ATTEND sa ligne : une fois la reponse recue, la ligne
 * est en base ({@link #immediately}). {@link #rowsWhere} reste pour les cas ou rien n'est attendu.</p>
 */
class AuditActionContextTest extends FullContextTest {

    static final String TENANT_A = FullContext.TENANT_A;
    static final String TENANT_B = FullContext.TENANT_B;
    static final String REALM_A = FullContext.REALM_A;
    static final String REALM_B = FullContext.REALM_B;

    /** Le client Keycloak de l'agent MCP (« Application graal », GRAAL_KEYCLOAK_AGENT_CLIENT_ID). */
    static final String AGENT = "agent-mcp";

    static final MediaType AUDIT = MediaType.parseMediaType("application/vnd.graal.systems.v1.auditaction+json");

    @Autowired
    AuditActionWebFilter filter;

    /** L'en-tête de réponse qui porte l'identifiant de la requête — celui que la ligne d'audit garde. */
    static final String REQUEST_ID = graal.systems.app.telemetry.RequestIdWebFilter.HEADER;

    /**
     * L'identifiant de la requête, lu dans la REPONSE ({@code X-Request-Id}, le traceId). Depuis le
     * 2026-10-19, l'identifiant fourni par l'appelant n'est plus repris : il ne peut plus servir de marqueur.
     */
    static String requestId(org.springframework.test.web.reactive.server.WebTestClient.ResponseSpec response) {
        String id = response.returnResult(byte[].class).getResponseHeaders().getFirst(REQUEST_ID);
        assertThat(id).as("en-tete %s de la reponse", REQUEST_ID).isNotBlank();
        return id;
    }

    @BeforeEach
    void twoTenants() {
        FullContext.seedTwoTenants();
    }

    @Test
    @DisplayName("une ecriture refusee par le RBAC laisse une ligne DENIED, avec le droit exige et le type CLIENT")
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
                // Le droit que le RBAC exigeait, pas une deduction du chemin.
                .containsEntry("action", "/project/create")
                .containsEntry("resource_type", "tenant")
                .containsEntry("resource_id", TENANT_A);
    }

    @Test
    @DisplayName("F8.10 : une LECTURE refusee laisse une ligne DENIED ; une lecture autorisee, une ligne READ ALLOWED")
    void readsAreRecorded() {
        String denied = requestId(this.client.get().uri("/api/v1/projects/c7-projet-a")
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
                .containsEntry("project_id", "c7-projet-a")
                .containsEntry("actor", "HUMAN")
                .containsEntry("kind", "READ");

        String allowed = requestId(this.client.get().uri("/api/v1/projects/c7-projet-a")
                .header("Authorization", "Bearer " + FullContext.userToken(REALM_A, "sub-a"))
                .header("X-Tenant", TENANT_A)
                .accept(MediaType.ALL)
                .exchange()
                .expectStatus().isOk());
        // La reponse est partie : la ligne est DEJA en base, sans attente.
        assertThat(immediately("request_id = '" + allowed + "'")).singleElement()
                .satisfies(line -> assertThat(line)
                        .containsEntry("result", "ALLOWED")
                        .containsEntry("http_status", "200")
                        .containsEntry("kind", "READ")
                        .containsEntry("actor", "HUMAN")
                        .containsEntry("action", "/project/read")
                        .containsEntry("project_id", "c7-projet-a"));
    }

    @Test
    @DisplayName("F8.10 : sous charge (200 ecritures et lectures concurrentes), chaque reponse a sa ligne, aucune perte")
    void nothingIsLostUnderLoad() {
        List<String> ids = new java.util.concurrent.CopyOnWriteArrayList<>();
        String user = FullContext.userToken(REALM_A, "sub-a");
        String agent = FullContext.clientToken(REALM_A, AGENT);
        long lostBefore = this.filter.lostCount();
        int n = 200;
        int concurrency = 48;
        // Les appels BLOQUANTS du client sur un ordonnanceur À EUX, jamais sur boundedElastic() :
        // le serveur est dans la même JVM et y fait ses propres appels bloquants (Blocking.call).
        // boundedElastic plafonne à 10 fils par cœur — 40 en CI (4 CPU) : les 48 appels du test
        // occupaient les 40 fils en attendant des réponses que le serveur ne pouvait plus
        // calculer, faute de fil. Aucune réponse en 30 s (graal-api-d9fhq, 2026-10-15) ; vert sur
        // un poste à 24 cœurs (240 fils). Un artefact du harnais, pas du produit : en production,
        // les clients ne partagent pas les fils de graal-api.
        reactor.core.scheduler.Scheduler clients = reactor.core.scheduler.Schedulers.newBoundedElastic(
                concurrency, Integer.MAX_VALUE, "audit-charge-client");
        try {
            reactor.core.publisher.Flux.range(0, n)
                    .flatMap(i -> {
                        boolean write = i % 2 == 0;
                        org.springframework.test.web.reactive.server.WebTestClient.RequestHeadersSpec<?> spec = write
                                ? this.client.patch().uri("/api/v1/jobs/c7-job-inconnu-" + i)
                                .contentType(MediaType.parseMediaType("application/json-patch+json"))
                                .bodyValue(List.of(Map.of("op", "replace", "path", "/description", "value", "x")))
                                : this.client.get().uri("/api/v1/projects/c7-projet-a");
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
        // Toutes les reponses sont rendues : toutes les lignes sont la, sans attente.
        // Un identifiant par requête (le traceId de chacune), tous distincts.
        assertThat(ids).hasSize(n).doesNotContainNull().doesNotHaveDuplicates();
        String in = "request_id in ('" + String.join("','", ids) + "')";
        assertThat(immediately(in)).hasSize(n);
        assertThat(this.filter.lostCount() - lostBefore).as("lignes perdues").isZero();
        assertThat(FullContext.queryString("select count(*) from s_iam.audit_action where " + in + " and actor = 'AGENT'"))
                .isEqualTo(String.valueOf((n + 2) / 3));
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("F8.10 : export CSV et JSON, filtres acteur et nature, reserve a /tenant/admin ou /audit/read")
    void theTrailIsExported() {
        String principal = "c7-export-" + UUID.randomUUID();
        FullContext.sql("insert into s_iam.audit_action(id, tenant_id, created, principal_type, principal_id, principal_name, action, method, path, result, http_status, actor, kind) values "
                + "('" + UUID.randomUUID() + "', '" + TENANT_A + "', timestamp '2026-03-01 10:00:00', 'USER', '" + principal + "', '=HYPERLINK(\"x\")', '/job/create', 'POST', '/api/v1/a,b', 'ALLOWED', 201, 'HUMAN', 'WRITE'), "
                + "('" + UUID.randomUUID() + "', '" + TENANT_A + "', timestamp '2026-03-01 10:00:01', 'CLIENT', '" + principal + "', 'agent', '/project/read', 'GET', '/api/v1/projects', 'ALLOWED', 200, 'AGENT', 'READ'), "
                // Une ligne d'AVANT la colonne actor/kind : deduite (CLIENT -> AGENT, GET -> READ).
                + "('" + UUID.randomUUID() + "', '" + TENANT_A + "', timestamp '2026-03-01 10:00:02', 'CLIENT', '" + principal + "', 'ancien', '/project/read', 'GET', '/api/v1/projects', 'ALLOWED', 200, null, null), "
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
        // Du plus recent au plus ancien ; la ligne d'avant la colonne est deduite.
        assertThat(lines[1]).contains(",AGENT,READ,CLIENT,").contains(",ancien,");
        // Formule neutralisee par une apostrophe, virgule entre guillemets.
        assertThat(lines[3]).contains("\"'=HYPERLINK(\"\"x\"\")\"").contains("\"/api/v1/a,b\"");

        List<?> json = this.client.get().uri("/api/v1/audit/actions/export?principal_id=" + principal + "&kind=WRITE")
                .header("Authorization", "Bearer " + admin).header("X-Tenant", TENANT_A).accept(MediaType.APPLICATION_JSON)
                .exchange().expectStatus().isOk()
                .expectBody(List.class).returnResult().getResponseBody();
        assertThat(json).singleElement().satisfies(line -> assertThat((Map<String, Object>) line)
                .containsEntry("actor", "HUMAN").containsEntry("kind", "WRITE").containsEntry("tenant_id", TENANT_A));

        // Accept text/csv sans format : CSV.
        this.client.get().uri("/api/v1/audit/actions/export?principal_id=" + principal)
                .header("Authorization", "Bearer " + admin).header("X-Tenant", TENANT_A).accept(MediaType.parseMediaType("text/csv"))
                .exchange().expectStatus().isOk()
                .expectHeader().contentTypeCompatibleWith(MediaType.parseMediaType("text/csv"));
        // Format inconnu : 400 nomme.
        this.client.get().uri("/api/v1/audit/actions/export?format=xml")
                .header("Authorization", "Bearer " + admin).header("X-Tenant", TENANT_A)
                .exchange().expectStatus().isEqualTo(HttpStatus.BAD_REQUEST)
                .expectBody().jsonPath("$.code").isEqualTo("WRONG_TYPE_PARAMETER");
        // Sans droit : 403 AVANT la premiere ligne (jamais un 200 tronque).
        this.client.get().uri("/api/v1/audit/actions/export?format=csv")
                .header("Authorization", "Bearer " + FullContext.userToken(REALM_A, "sub-c")).header("X-Tenant", TENANT_A)
                .exchange().expectStatus().isEqualTo(HttpStatus.FORBIDDEN)
                .expectBody().jsonPath("$.code").isEqualTo("UNAUTHORIZED");
        this.client.get().uri("/api/v1/audit/actions/export")
                .header("Authorization", "Bearer " + FullContext.clientToken(REALM_A, AGENT)).header("X-Tenant", TENANT_A)
                .exchange().expectStatus().isEqualTo(HttpStatus.FORBIDDEN);
    }

    /**
     * Les operations d'ecriture qu'appellent les outils MCP (web/apps/mcp/src/tools/write.ts :
     * upload_code, create_job, run_job, schedule_job, et la notification qui suit chaque
     * ecriture reussie), presentees par le jeton machine de l'agent : chacune laisse une ligne
     * {@code principal_type = CLIENT}, autorisee ou non.
     */
    @Test
    @DisplayName("chaque operation d'ecriture des outils MCP laisse une ligne principal_type=CLIENT")
    void everyMcpWriteOperationLeavesAClientLine() {
        String agent = FullContext.clientToken(REALM_A, AGENT);
        record Call(String method, String uri, String contentType, String operationId, Object body) {
        }
        List<Call> calls = List.of(
                new Call("POST", "/api/v1/projects/c7-projet-a/jobs", "application/vnd.graal.systems.v1.job+json",
                        "createJobForProject", Map.of("name", "job de l'agent", "type", "bash")),
                new Call("POST", "/api/v1/jobs/c7-job-inconnu/runs", "application/vnd.graal.systems.v1.run+json",
                        "createRunForJob", Map.of()),
                new Call("PATCH", "/api/v1/jobs/c7-job-inconnu", "application/json-patch+json",
                        "updateJob", List.of(Map.of("op", "add", "path", "/schedule", "value", "0 6 * * *"))),
                new Call("POST", "/api/v1/notifications", "application/vnd.graal.systems.v1.notification+json",
                        "sendNotification", Map.of("title", "agent", "message", "fait")));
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
        assertThat(this.filter.lostCount()).as("aucune ligne perdue").isZero();
    }

    @Test
    @DisplayName("une ecriture AUTORISEE d'un agent : ALLOWED, statut de succes, id de la ressource creee")
    void anAllowedWriteByAnAgentIsRecordedWithTheCreatedId() {
        FullContext.sql("insert into s_iam.role_assignment(id, tenant_id, role_id, principal_id, principal_type, resource_id, resource_type, created, updated) values "
                + "('c7-ra-agent-a', '" + TENANT_A + "', '0000-0000-0000-0001', 'agent-createur', 'client', '" + TENANT_A + "', 'tenant', now(), now()) "
                + "on conflict do nothing");
        EntityExchangeResult<byte[]> result = this.client.post().uri("/api/v1/projects")
                .header("Authorization", "Bearer " + FullContext.clientToken(REALM_A, "agent-createur"))
                .header("X-Tenant", TENANT_A)
                .contentType(MediaType.parseMediaType("application/vnd.graal.systems.v1.project+json"))
                .accept(MediaType.ALL)
                .bodyValue(Map.of("name", "cree par un agent", "description", "autorise", "owner", "c7-user-a"))
                .exchange()
                .expectBody().returnResult();
        assertThat(result.getStatus().is2xxSuccessful()).as("creation : %s", new String(result.getResponseBodyContent() == null ? new byte[0] : result.getResponseBodyContent())).isTrue();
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
    @DisplayName("aucune donnee sensible dans la ligne : ni corps, ni query, ni jeton ; IP de X-Real-IP, jamais de X-Forwarded-For")
    void noSensitiveDataInTheLine() {
        String secret = "valeur-secrete-" + UUID.randomUUID();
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
            assertThat(value).as("colonne %s", column.getKey())
                    .doesNotContain(secret)
                    .doesNotContain(token)
                    .doesNotContain("6.6.6.6");
        }
    }

    @Test
    @DisplayName("GET /audit/actions : pagination par curseur, sans doublon ni trou, du plus recent au plus ancien")
    void theTrailPagesByCursor() {
        String principal = "c7-pagination-" + UUID.randomUUID();
        List<String> inserted = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            String id = UUID.randomUUID().toString();
            inserted.add(id);
            FullContext.sql("insert into s_iam.audit_action(id, tenant_id, created, principal_type, principal_id, action, method, path, result, http_status) values "
                    + "('" + id + "', '" + TENANT_A + "', timestamp '2026-01-01 10:00:0" + i + "', 'CLIENT', '" + principal + "', '/job/create', 'POST', '/api/v1/x', 'ALLOWED', 201)");
        }
        // Deux lignes au MEME instant : l'id les departage, le curseur ne doit ni sauter ni repeter.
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
        assertThat(seen).as("toutes les lignes, une fois chacune").hasSize(6).doesNotHaveDuplicates()
                .containsExactlyInAnyOrderElementsOf(inserted);
        // Du plus recent au plus ancien : la derniere lue est celle de 10:00:00.
        assertThat(seen.getLast()).isEqualTo(inserted.getFirst());
    }

    @Test
    @DisplayName("GET /audit/actions : filtres, et reserve a TENANT_ADMIN ou /audit/read")
    void theTrailIsFilteredAndGuarded() {
        String principal = "c7-filtre-" + UUID.randomUUID();
        FullContext.sql("insert into s_iam.audit_action(id, tenant_id, created, principal_type, principal_id, project_id, action, method, path, result, http_status) values "
                        + "('" + UUID.randomUUID() + "', '" + TENANT_A + "', timestamp '2026-02-01 10:00:00', 'CLIENT', '" + principal + "', 'p1', '/job/create', 'POST', '/api/v1/x', 'DENIED', 400), "
                        + "('" + UUID.randomUUID() + "', '" + TENANT_A + "', timestamp '2026-02-02 10:00:00', 'CLIENT', '" + principal + "', 'p2', '/run/create', 'POST', '/api/v1/y', 'ALLOWED', 201), "
                        // La meme ligne dans le locataire B : jamais visible de A.
                        + "('" + UUID.randomUUID() + "', '" + TENANT_B + "', timestamp '2026-02-02 10:00:00', 'CLIENT', '" + principal + "', 'p2', '/run/create', 'POST', '/api/v1/y', 'ALLOWED', 201)");
        String admin = FullContext.userToken(REALM_A, "sub-a");

        assertThat(count(admin, TENANT_A, "principal_id=" + principal)).isEqualTo(2);
        assertThat(count(admin, TENANT_A, "principal_id=" + principal + "&result=denied")).isEqualTo(1);
        assertThat(count(admin, TENANT_A, "principal_id=" + principal + "&project_id=p2&action=/run/create")).isEqualTo(1);
        assertThat(count(admin, TENANT_A, "principal_id=" + principal + "&principal_type=USER")).isZero();
        assertThat(count(admin, TENANT_A, "principal_id=" + principal + "&from=2026-02-02T00:00:00Z")).isEqualTo(1);
        assertThat(count(admin, TENANT_A, "principal_id=" + principal + "&to=2026-02-02T00:00:00Z")).isEqualTo(1);

        // Un filtre ou un curseur illisible : 400 nomme, pas 500.
        this.client.get().uri("/api/v1/audit/actions?cursor=pas-un-curseur")
                .header("Authorization", "Bearer " + admin).header("X-Tenant", TENANT_A).accept(AUDIT)
                .exchange().expectStatus().isEqualTo(HttpStatus.BAD_REQUEST)
                .expectBody().jsonPath("$.code").isEqualTo("WRONG_TYPE_PARAMETER");
        this.client.get().uri("/api/v1/audit/actions?limit=0")
                .header("Authorization", "Bearer " + admin).header("X-Tenant", TENANT_A).accept(AUDIT)
                .exchange().expectStatus().isEqualTo(HttpStatus.BAD_REQUEST);

        // Sans /tenant/admin ni /audit/read : refusé, 403 UNAUTHORIZED (dette 13 ; 400 avant le 2026-10-02).
        this.client.get().uri("/api/v1/audit/actions")
                .header("Authorization", "Bearer " + FullContext.userToken(REALM_A, "sub-c")).header("X-Tenant", TENANT_A).accept(AUDIT)
                .exchange().expectStatus().isEqualTo(HttpStatus.FORBIDDEN)
                .expectBody().jsonPath("$.code").isEqualTo("UNAUTHORIZED");
        this.client.get().uri("/api/v1/audit/actions")
                .header("Authorization", "Bearer " + FullContext.clientToken(REALM_A, AGENT)).header("X-Tenant", TENANT_A).accept(AUDIT)
                .exchange().expectStatus().isEqualTo(HttpStatus.FORBIDDEN);
        // Le jeton du realm A ne lit pas le journal de B.
        this.client.get().uri("/api/v1/audit/actions")
                .header("Authorization", "Bearer " + admin).header("X-Tenant", TENANT_B).accept(AUDIT)
                .exchange().expectStatus().value(status -> assertThat(status).isIn(400, 401));
    }

    @Test
    @DisplayName("le role seede Audit Reader (/audit/read) suffit pour lire le journal")
    void theAuditReaderRoleReadsTheTrail() {
        FullContext.sql("insert into s_iam.role_assignment(id, tenant_id, role_id, principal_id, principal_type, resource_id, resource_type, created, updated) values "
                + "('c7-ra-auditeur', '" + TENANT_B + "', '0000-0000-0000-0050', 'auditeur-b', 'client', '" + TENANT_B + "', 'tenant', now(), now()) "
                + "on conflict do nothing");
        this.client.get().uri("/api/v1/audit/actions")
                .header("Authorization", "Bearer " + FullContext.clientToken(REALM_B, "auditeur-b")).header("X-Tenant", TENANT_B).accept(AUDIT)
                .exchange().expectStatus().isOk();
    }

    @Test
    @DisplayName("la table est en ajout seul : UPDATE, DELETE et TRUNCATE refuses par la base")
    void theTableIsAppendOnly() {
        String id = UUID.randomUUID().toString();
        FullContext.sql("insert into s_iam.audit_action(id, tenant_id, created, principal_type, action, method, path, result) values "
                + "('" + id + "', '" + TENANT_A + "', now(), 'USER', '/x/create', 'POST', '/api/v1/x', 'ALLOWED')");
        assertThatThrownBy(() -> FullContext.sql("update s_iam.audit_action set result = 'DENIED' where id = '" + id + "'"))
                .hasMessageContaining("ajout seul");
        assertThatThrownBy(() -> FullContext.sql("delete from s_iam.audit_action where id = '" + id + "'"))
                .hasMessageContaining("ajout seul");
        assertThatThrownBy(() -> FullContext.sql("truncate s_iam.audit_action"))
                .hasMessageContaining("ajout seul");
        assertThat(FullContext.queryString("select result from s_iam.audit_action where id = '" + id + "'")).isEqualTo("ALLOWED");
    }

    // --- outillage -----------------------------------------------------------------------------

    private int count(String token, String tenant, String query) {
        List<?> body = this.client.get().uri("/api/v1/audit/actions?" + query)
                .header("Authorization", "Bearer " + token).header("X-Tenant", tenant).accept(AUDIT)
                .exchange().expectStatus().isOk()
                .expectBody(List.class).returnResult().getResponseBody();
        return body == null ? 0 : body.size();
    }

    /** Les lignes qui passent {@code where}, lues UNE fois, sans attendre : la reponse attend sa ligne. */
    private static List<Map<String, String>> immediately(String where) {
        return select("select * from s_iam.audit_action where " + where);
    }

    /** L'unique ligne qui passe {@code where}, attendue au plus 10 s. */
    private static Map<String, String> single(String where) {
        List<Map<String, String>> rows = rowsWhere(where, 1, 10_000);
        assertThat(rows).as("lignes du journal ou " + where).hasSize(1);
        return rows.getFirst();
    }

    /** Les lignes qui passent {@code where}, relues jusqu'a en avoir {@code expected} (ou la fin du delai). */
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
