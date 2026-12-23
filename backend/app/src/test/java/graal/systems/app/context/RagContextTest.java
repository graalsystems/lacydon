package graal.systems.app.context;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.client.MultipartBodyBuilder;
import org.springframework.test.web.reactive.server.EntityExchangeResult;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.reactive.function.BodyInserters;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayOutputStream;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * RAG (F7.7, ADR 0080 §4) in the REAL context: an index of a project, text and PDF documents
 * indexed through the gateway (vectors of the fake server, deterministic bag of words), a search that
 * finds the right excerpt, a sourced answer that cites its excerpts, and permissions per project. The
 * harness PostgreSQL does not have pgvector: it is the PORTABLE engine that answers here (the pgvector engine
 * is proven by {@code RagVectorBackendsTest}).
 */
class RagContextTest extends FullContextTest {

    static final String TENANT_A = FullContext.TENANT_A;

    private final ObjectMapper json = new ObjectMapper();
    private String project;
    private String reader;
    private String contributor;

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
        FakeLlmServer.get().reset();
        this.project = "c7rag-project-" + UUID.randomUUID();
        this.reader = "c7rag-reader-" + UUID.randomUUID();
        this.contributor = "c7rag-contrib-" + UUID.randomUUID();
        FullContext.sql(
                "insert into s_system.project(id, tenant_id, name, description, scope, created, updated, locked, favorite, badge, owner) values "
                        + "('" + this.project + "', '" + TENANT_A + "', 'Project RAG', 'rag', 'user', now(), now(), false, false, '#0a0a0a', 'c7-user-a')",
                "insert into s_iam.\"user\"(id, tenant_id, remote_user_id, username, password, email, locked, created, updated) values "
                        + "('" + this.reader + "', '" + TENANT_A + "', 'sub-" + this.reader + "', '" + this.reader + "', '***', '" + this.reader + "@graal.test', false, now(), now()), "
                        + "('" + this.contributor + "', '" + TENANT_A + "', 'sub-" + this.contributor + "', '" + this.contributor + "', '***', '" + this.contributor + "@graal.test', false, now(), now())",
                "insert into s_iam.role_assignment(id, tenant_id, role_id, principal_id, principal_type, resource_id, resource_type, created, updated) values "
                        + "('" + UUID.randomUUID() + "', '" + TENANT_A + "', '0000-0000-0000-0007', '" + this.reader + "', 'user', '" + this.project + "', 'project', now(), now()), "
                        + "('" + UUID.randomUUID() + "', '" + TENANT_A + "', '0000-0000-0000-0005', '" + this.contributor + "', 'user', '" + this.project + "', 'project', now(), now())");
    }

    /** The rows set by {@link #seed()}: without this cleanup, the shared database of the contexts grows with each test
     *  (the global map of {@code AssignmentsReadContextTest} exceeded 256 KiB). */
    @AfterEach
    void forget() {
        FullContext.sql(
                "delete from s_iam.role_assignment where principal_id in ('" + this.reader + "', '" + this.contributor + "')",
                "delete from s_iam.\"user\" where id in ('" + this.reader + "', '" + this.contributor + "')");
    }

    private static String token(String subject) {
        return FullContext.userToken(FullContext.REALM_A, subject);
    }

    private EntityExchangeResult<String> call(HttpMethod method, String uri, String token, Object body) {
        WebTestClient.RequestBodySpec spec = this.client.method(method).uri(uri).accept(MediaType.ALL)
                .header("Authorization", "Bearer " + token).header("X-Tenant", TENANT_A);
        if (body != null) {
            return spec.contentType(MediaType.APPLICATION_JSON).bodyValue(body).exchange().expectBody(String.class).returnResult();
        }
        return spec.exchange().expectBody(String.class).returnResult();
    }

    private JsonNode body(EntityExchangeResult<String> r) {
        return this.json.readTree(r.getResponseBody() == null ? "{}" : r.getResponseBody());
    }

    static byte[] pdf(String text) throws Exception {
        try (PDDocument document = new PDDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            PDPage page = new PDPage();
            document.addPage(page);
            try (PDPageContentStream content = new PDPageContentStream(document, page)) {
                content.beginText();
                content.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12);
                content.newLineAtOffset(72, 700);
                content.showText(text);
                content.endText();
            }
            document.save(out);
            return out.toByteArray();
        }
    }

    @Test
    @DisplayName("an index is filled with texts and PDFs, finds the right excerpt, and answers citing its sources")
    void anIndexAnswersWithItsSources() throws Exception {
        String alice = token("sub-a");
        EntityExchangeResult<String> created = call(HttpMethod.POST, "/api/v1/rag/indexes", alice,
                Map.of("project_id", this.project, "name", "juridique", "chunk_size", 400));
        assertThat(created.getStatus().value()).as(created.getResponseBody()).isEqualTo(201);
        String index = body(created).path("id").asText();
        assertThat(body(created).path("embedding_model").asText()).isEqualTo(FakeLlmServer.EMBEDDING_MODEL);
        String base = "/api/v1/rag/indexes/" + index;

        String contributor = token("sub-" + this.contributor);
        EntityExchangeResult<String> doc1 = call(HttpMethod.POST, base + "/documents", contributor, Map.of("title", "Claims procedure",
                "content", "Closed claim files are kept for five years, then archived. Contact: archives@assureur.fr"));
        assertThat(doc1.getStatus().value()).as(doc1.getResponseBody()).isEqualTo(201);
        assertThat(String.valueOf(FakeLlmServer.get().lastRequest().get("input")))
                .as("the embedding model does not see the email address").contains("[EMAIL]").doesNotContain("archives@assureur.fr");
        assertThat(call(HttpMethod.POST, base + "/documents", contributor, Map.of("title", "Energy note",
                "content", "Regional electricity consumption falls in summer and rises in winter.")).getStatus().value()).isEqualTo(201);
        MultipartBodyBuilder multipart = new MultipartBodyBuilder();
        multipart.part("file", new ByteArrayResource(pdf("Home insurance deductibles are reviewed every January.")) {
            @Override
            public String getFilename() {
                return "deductibles.pdf";
            }
        }).contentType(MediaType.APPLICATION_PDF);
        EntityExchangeResult<String> file = this.client.post().uri(base + "/files").header("Authorization", "Bearer " + contributor)
                .header("X-Tenant", TENANT_A).contentType(MediaType.MULTIPART_FORM_DATA)
                .body(BodyInserters.fromMultipartData(multipart.build())).exchange().expectBody(String.class).returnResult();
        assertThat(file.getStatus().value()).as(file.getResponseBody()).isEqualTo(201);
        assertThat(body(file).path("mime_type").asText()).isEqualTo("application/pdf");

        JsonNode info = body(call(HttpMethod.GET, base, alice, null));
        assertThat(info.path("dimension").asInt()).isEqualTo(FakeLlmServer.DIMENSION);
        assertThat(info.path("backend").asText()).isEqualTo("portable");
        assertThat(info.path("document_count").asInt()).isEqualTo(3);

        JsonNode hits = body(call(HttpMethod.POST, base + "/query", token("sub-" + this.reader),
                Map.of("query", "how long claim files are kept", "top_k", 2)));
        assertThat(hits.size()).isEqualTo(2);
        assertThat(hits.get(0).path("title").asText()).isEqualTo("Claims procedure");
        JsonNode pdfHit = body(call(HttpMethod.POST, base + "/query", alice, Map.of("query", "home insurance deductibles january", "top_k", 1)));
        assertThat(pdfHit.get(0).path("title").asText()).isEqualTo("deductibles.pdf");

        FakeLlmServer.get().respondWith(request -> "Closed files are kept for five years, then archived [1].");
        EntityExchangeResult<String> asked = call(HttpMethod.POST, base + "/chat", token("sub-" + this.reader),
                Map.of("question", "How long is a claim file kept?", "top_k", 2));
        assertThat(asked.getStatus().value()).as(asked.getResponseBody()).isEqualTo(200);
        JsonNode answer = body(asked);
        assertThat(answer.path("answer").asText()).contains("five years");
        assertThat(answer.path("cited").toString()).isEqualTo("[1]");
        assertThat(answer.path("sources").get(0).path("n").asInt()).isEqualTo(1);
        assertThat(answer.path("sources").get(0).path("title").asText()).isEqualTo("Claims procedure");
        String prompt = String.valueOf(FakeLlmServer.get().lastRequest().get("messages"));
        assertThat(prompt).contains("[1] Claims procedure").contains("kept for five years").contains("Cite every statement").doesNotContain("archives@assureur.fr");
        assertThat(FullContext.queryString("select count(*) from s_ai.llm_usage where project_id = '" + this.project + "' and operation = 'rag.chat'"))
                .as("the answer is counted against the project budget").isEqualTo("1");
    }

    @Test
    @DisplayName("per-project permissions: absent for whoever does not read, 403 for a reader who writes, nothing for another tenant")
    void rightsArePerProject() {
        String alice = token("sub-a");
        String index = body(call(HttpMethod.POST, "/api/v1/rag/indexes", alice, Map.of("project_id", this.project, "name", "rights"))).path("id").asText();
        String base = "/api/v1/rag/indexes/" + index;

        assertThat(call(HttpMethod.POST, "/api/v1/rag/indexes", token("sub-c"), Map.of("project_id", this.project, "name", "x")).getStatus().value())
                .isEqualTo(403);
        assertThat(call(HttpMethod.GET, base, token("sub-c"), null).getStatus().value()).as("anti-oracle").isEqualTo(404);
        assertThat(call(HttpMethod.POST, base + "/query", token("sub-c"), Map.of("query", "x")).getStatus().value()).isEqualTo(404);
        assertThat(call(HttpMethod.GET, base, token("sub-" + this.reader), null).getStatus().value()).isEqualTo(200);
        assertThat(call(HttpMethod.POST, base + "/documents", token("sub-" + this.reader), Map.of("title", "t", "content", "c")).getStatus().value())
                .as("a Project Reader does not write").isEqualTo(403);
        assertThat(call(HttpMethod.DELETE, base, token("sub-" + this.contributor), null).getStatus().value())
                .as("a Project Contributor does not delete the index").isEqualTo(403);
        EntityExchangeResult<String> bob = this.client.get().uri(base).header("Authorization", "Bearer " + FullContext.userToken(FullContext.REALM_B, "sub-b"))
                .header("X-Tenant", FullContext.TENANT_B).exchange().expectBody(String.class).returnResult();
        assertThat(bob.getStatus().value()).as("another tenant's index does not exist").isEqualTo(404);

        EntityExchangeResult<String> table = call(HttpMethod.POST, base + "/tables", alice, Map.of("query", "select 1"));
        assertThat(table.getStatus().value()).as("no trino warehouse in the harness: explicit refusal").isEqualTo(400);
        assertThat(table.getResponseBody()).contains("DATAWAREHOUSE_TRINO_REQUIRED");

        EntityExchangeResult<String> doc = call(HttpMethod.POST, base + "/documents", alice, Map.of("title", "t", "content", "a text to remove"));
        String document = body(doc).path("id").asText();
        assertThat(call(HttpMethod.DELETE, base + "/documents/" + document, alice, null).getStatus().value()).isEqualTo(204);
        assertThat(call(HttpMethod.DELETE, base + "/documents/" + document, alice, null).getStatus().value()).isEqualTo(404);
        assertThat(call(HttpMethod.DELETE, base, alice, null).getStatus().value()).isEqualTo(204);
        assertThat(call(HttpMethod.GET, base, alice, null).getStatus().value()).isEqualTo(404);
        assertThat(FullContext.queryString("select count(*) from s_ai.rag_chunk where index_id = '" + index + "'")).isEqualTo("0");
    }
}
