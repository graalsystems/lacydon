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
 * Le RAG (F7.7, ADR 0080 §4) dans le VRAI contexte : un index d'un projet, des documents texte et PDF
 * indexés par la passerelle (vecteurs du faux serveur, sac de mots déterministe), une recherche qui
 * retrouve le bon extrait, une réponse sourcée qui cite ses extraits, et les droits par projet. Le
 * PostgreSQL du harnais n'a pas pgvector : c'est le moteur PORTABLE qui répond ici (le moteur pgvector
 * est prouvé par {@code RagVectorBackendsTest}).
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
        this.project = "c7rag-projet-" + UUID.randomUUID();
        this.reader = "c7rag-lecteur-" + UUID.randomUUID();
        this.contributor = "c7rag-contrib-" + UUID.randomUUID();
        FullContext.sql(
                "insert into s_system.project(id, tenant_id, name, description, scope, created, updated, locked, favorite, badge, owner) values "
                        + "('" + this.project + "', '" + TENANT_A + "', 'Projet RAG', 'rag', 'user', now(), now(), false, false, '#0a0a0a', 'c7-user-a')",
                "insert into s_iam.\"user\"(id, tenant_id, remote_user_id, username, password, email, locked, created, updated) values "
                        + "('" + this.reader + "', '" + TENANT_A + "', 'sub-" + this.reader + "', '" + this.reader + "', '***', '" + this.reader + "@graal.test', false, now(), now()), "
                        + "('" + this.contributor + "', '" + TENANT_A + "', 'sub-" + this.contributor + "', '" + this.contributor + "', '***', '" + this.contributor + "@graal.test', false, now(), now())",
                "insert into s_iam.role_assignment(id, tenant_id, role_id, principal_id, principal_type, resource_id, resource_type, created, updated) values "
                        + "('" + UUID.randomUUID() + "', '" + TENANT_A + "', '0000-0000-0000-0007', '" + this.reader + "', 'user', '" + this.project + "', 'project', now(), now()), "
                        + "('" + UUID.randomUUID() + "', '" + TENANT_A + "', '0000-0000-0000-0005', '" + this.contributor + "', 'user', '" + this.project + "', 'project', now(), now())");
    }

    /** Les lignes posées par {@link #seed()} : sans ce ménage, la base partagée des contextes grossit à chaque test
     *  (la carte globale de {@code AssignmentsReadContextTest} dépassait 256 Kio). */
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
    @DisplayName("un index se remplit de textes et de PDF, retrouve le bon extrait, et répond en citant ses sources")
    void anIndexAnswersWithItsSources() throws Exception {
        String alice = token("sub-a");
        EntityExchangeResult<String> created = call(HttpMethod.POST, "/api/v1/rag/indexes", alice,
                Map.of("project_id", this.project, "name", "juridique", "chunk_size", 400));
        assertThat(created.getStatus().value()).as(created.getResponseBody()).isEqualTo(201);
        String index = body(created).path("id").asText();
        assertThat(body(created).path("embedding_model").asText()).isEqualTo(FakeLlmServer.EMBEDDING_MODEL);
        String base = "/api/v1/rag/indexes/" + index;

        String contributor = token("sub-" + this.contributor);
        EntityExchangeResult<String> doc1 = call(HttpMethod.POST, base + "/documents", contributor, Map.of("title", "Procédure sinistres",
                "content", "Les dossiers de sinistre clos sont conservés cinq ans, puis archivés. Contact : archives@assureur.fr"));
        assertThat(doc1.getStatus().value()).as(doc1.getResponseBody()).isEqualTo(201);
        assertThat(String.valueOf(FakeLlmServer.get().lastRequest().get("input")))
                .as("le modèle de vecteurs ne voit pas le courriel").contains("[COURRIEL]").doesNotContain("archives@assureur.fr");
        assertThat(call(HttpMethod.POST, base + "/documents", contributor, Map.of("title", "Note énergie",
                "content", "La consommation électrique régionale baisse en été et monte en hiver.")).getStatus().value()).isEqualTo(201);
        MultipartBodyBuilder multipart = new MultipartBodyBuilder();
        multipart.part("file", new ByteArrayResource(pdf("Les franchises des contrats habitation sont revues chaque janvier.")) {
            @Override
            public String getFilename() {
                return "franchises.pdf";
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
                Map.of("query", "combien de temps les dossiers de sinistre sont conservés", "top_k", 2)));
        assertThat(hits.size()).isEqualTo(2);
        assertThat(hits.get(0).path("title").asText()).isEqualTo("Procédure sinistres");
        JsonNode pdfHit = body(call(HttpMethod.POST, base + "/query", alice, Map.of("query", "franchises contrats habitation janvier", "top_k", 1)));
        assertThat(pdfHit.get(0).path("title").asText()).isEqualTo("franchises.pdf");

        FakeLlmServer.get().respondWith(request -> "Les dossiers clos sont conservés cinq ans, puis archivés [1].");
        EntityExchangeResult<String> asked = call(HttpMethod.POST, base + "/chat", token("sub-" + this.reader),
                Map.of("question", "Combien de temps conserve-t-on un dossier de sinistre ?", "top_k", 2));
        assertThat(asked.getStatus().value()).as(asked.getResponseBody()).isEqualTo(200);
        JsonNode answer = body(asked);
        assertThat(answer.path("answer").asText()).contains("cinq ans");
        assertThat(answer.path("cited").toString()).isEqualTo("[1]");
        assertThat(answer.path("sources").get(0).path("n").asInt()).isEqualTo(1);
        assertThat(answer.path("sources").get(0).path("title").asText()).isEqualTo("Procédure sinistres");
        String prompt = String.valueOf(FakeLlmServer.get().lastRequest().get("messages"));
        assertThat(prompt).contains("[1] Procédure sinistres").contains("conservés cinq ans").contains("Cite chaque affirmation").doesNotContain("archives@assureur.fr");
        assertThat(FullContext.queryString("select count(*) from s_ai.llm_usage where project_id = '" + this.project + "' and operation = 'rag.chat'"))
                .as("la réponse est comptée au budget du projet").isEqualTo("1");
    }

    @Test
    @DisplayName("droits par projet : absent pour qui ne lit pas, 403 pour un lecteur qui écrit, rien pour un autre locataire")
    void rightsArePerProject() {
        String alice = token("sub-a");
        String index = body(call(HttpMethod.POST, "/api/v1/rag/indexes", alice, Map.of("project_id", this.project, "name", "droits"))).path("id").asText();
        String base = "/api/v1/rag/indexes/" + index;

        assertThat(call(HttpMethod.POST, "/api/v1/rag/indexes", token("sub-c"), Map.of("project_id", this.project, "name", "x")).getStatus().value())
                .isEqualTo(403);
        assertThat(call(HttpMethod.GET, base, token("sub-c"), null).getStatus().value()).as("anti-oracle").isEqualTo(404);
        assertThat(call(HttpMethod.POST, base + "/query", token("sub-c"), Map.of("query", "x")).getStatus().value()).isEqualTo(404);
        assertThat(call(HttpMethod.GET, base, token("sub-" + this.reader), null).getStatus().value()).isEqualTo(200);
        assertThat(call(HttpMethod.POST, base + "/documents", token("sub-" + this.reader), Map.of("title", "t", "content", "c")).getStatus().value())
                .as("un Project Reader n'écrit pas").isEqualTo(403);
        assertThat(call(HttpMethod.DELETE, base, token("sub-" + this.contributor), null).getStatus().value())
                .as("un Project Contributor ne supprime pas l'index").isEqualTo(403);
        EntityExchangeResult<String> bob = this.client.get().uri(base).header("Authorization", "Bearer " + FullContext.userToken(FullContext.REALM_B, "sub-b"))
                .header("X-Tenant", FullContext.TENANT_B).exchange().expectBody(String.class).returnResult();
        assertThat(bob.getStatus().value()).as("l'index d'un autre locataire n'existe pas").isEqualTo(404);

        EntityExchangeResult<String> table = call(HttpMethod.POST, base + "/tables", alice, Map.of("query", "select 1"));
        assertThat(table.getStatus().value()).as("pas d'entrepôt trino dans le harnais : refus nommé").isEqualTo(400);
        assertThat(table.getResponseBody()).contains("DATAWAREHOUSE_TRINO_REQUIRED");

        EntityExchangeResult<String> doc = call(HttpMethod.POST, base + "/documents", alice, Map.of("title", "t", "content", "un texte à retirer"));
        String document = body(doc).path("id").asText();
        assertThat(call(HttpMethod.DELETE, base + "/documents/" + document, alice, null).getStatus().value()).isEqualTo(204);
        assertThat(call(HttpMethod.DELETE, base + "/documents/" + document, alice, null).getStatus().value()).isEqualTo(404);
        assertThat(call(HttpMethod.DELETE, base, alice, null).getStatus().value()).isEqualTo(204);
        assertThat(call(HttpMethod.GET, base, alice, null).getStatus().value()).isEqualTo(404);
        assertThat(FullContext.queryString("select count(*) from s_ai.rag_chunk where index_id = '" + index + "'")).isEqualTo("0");
    }
}
