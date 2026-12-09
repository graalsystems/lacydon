package graal.systems.app.context;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.sun.net.httpserver.HttpServer;
import graal.systems.code.etl.EtlInterpreter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.reactive.server.EntityExchangeResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * La galerie de gabarits low-code et les actions sur un DAG, dans le VRAI contexte (2026-10-06) : les six
 * opérations quittent le repli 501 ({@code findTemplates}, {@code findTemplateVersions},
 * {@code findTemplateMetadata}, {@code GenerateTemplate}, {@code findTasks}, {@code applyTask}).
 *
 * <p>Par opération : le succès (Tenant Administrator, et Tenant Member en lecture), le refus sans droit
 * (carole, sans affectation : 403 ; dora, Tenant Member, n'a pas {@code /lowcode/execute} : 403), le refus
 * d'un autre locataire (jeton du realm B présenté au locataire A : 401). Le service low-code est simulé
 * (serveur HTTP du JDK) : il note ce qu'il reçoit, et un refus ne doit jamais l'atteindre.</p>
 */
class LowCodeGalleryContextTest extends FullContextTest {

    static final String TENANT_A = FullContext.TENANT_A;
    static final JsonMapper JSON = JsonMapper.builder().build();

    static final String DAG = "{\"id\":\"d\",\"tasks\":[{\"id\":\"r\",\"type\":\"read\",\"params\":{\"type\":\"file\","
            + "\"connector\":{\"type\":\"local\"},\"object\":{\"type\":\"parquet\",\"path\":\"/tmp/x\"}}}]}";

    HttpServer lowcode;
    final List<String> received = new CopyOnWriteArrayList<>();
    Object previousUrl;

    @BeforeEach
    void seed() throws IOException {
        FullContext.seedTwoTenants();
        FullContext.sql(
                // dora : Tenant Member (/lowcode/read seul) ; eve : Tenant Developer (/lowcode/*).
                "insert into s_iam.\"user\"(id, tenant_id, remote_user_id, username, password, email, locked, created, updated) values "
                        + "('c7-user-d', '" + TENANT_A + "', 'sub-d', 'dora', '***************', 'dora@graal.test', false, now(), now()), "
                        + "('c7-user-e', '" + TENANT_A + "', 'sub-e', 'eve', '***************', 'eve@graal.test', false, now(), now()) on conflict do nothing",
                "insert into s_iam.role_assignment(id, tenant_id, role_id, principal_id, principal_type, resource_id, resource_type, created, updated) values "
                        + "('c7-ra-d', '" + TENANT_A + "', '0000-0000-0000-0003', 'c7-user-d', 'user', '" + TENANT_A + "', 'tenant', now(), now()), "
                        + "('c7-ra-e', '" + TENANT_A + "', '0000-0000-0000-1003', 'c7-user-e', 'user', '" + TENANT_A + "', 'tenant', now(), now()) on conflict do nothing");

        this.lowcode = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        this.lowcode.createContext("/tasks/actions", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            this.received.add(body);
            JsonNode action = JSON.readTree(body);
            byte[] reply;
            if ("verify".equals(action.path("type").asString(""))) {
                reply = "[{\"r\":[{\"name\":\"c\",\"type\":\"str\"}]},[\"pandas\",\"pyspark\"]]".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
            } else {
                reply = "PK-archive-simulee".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/zip");
                exchange.getResponseHeaders().add("Content-Disposition", "attachment; filename=\"etl_code_archive.zip\"");
            }
            exchange.sendResponseHeaders(200, reply.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(reply);
            }
        });
        this.lowcode.start();
        EtlInterpreter interpreter = this.context.getBean(EtlInterpreter.class);
        this.previousUrl = ReflectionTestUtils.getField(interpreter, "etlUrl");
        interpreter.setEtlUrl("http://127.0.0.1:" + this.lowcode.getAddress().getPort());
    }

    @AfterEach
    void stop() {
        this.context.getBean(EtlInterpreter.class).setEtlUrl(String.valueOf(this.previousUrl));
        this.lowcode.stop(0);
    }

    private EntityExchangeResult<byte[]> call(String method, String uri, String token, String tenant, String body) {
        var spec = this.client.method(org.springframework.http.HttpMethod.valueOf(method)).uri(uri)
                .header("Authorization", "Bearer " + token).header("X-Tenant", tenant)
                .accept(MediaType.ALL);
        return (body == null ? spec : spec.contentType(MediaType.APPLICATION_JSON).bodyValue(body))
                .exchange().expectBody(byte[].class).returnResult();
    }

    private static String text(EntityExchangeResult<byte[]> r) {
        return r.getResponseBody() == null ? "" : new String(r.getResponseBody(), StandardCharsets.UTF_8);
    }

    static final String VALUES = """
            {"bucket":"energie-demo","input_path":"raw/eco2mix/","structure":[{"name":"code_insee_region","type":"str"}],
             "column":"code_insee_region","value":"11","output_path":"curated/idf"}""";

    @Test
    @DisplayName("galerie : liste, versions, métadonnée et rendu pour le Tenant Administrator ; gabarit inconnu → 404")
    void galleryForTheAdministrator() {
        String alice = FullContext.userToken(FullContext.REALM_A, "sub-a");

        EntityExchangeResult<byte[]> list = call("GET", "/api/v1/templates", alice, TENANT_A, null);
        assertThat(list.getStatus().value()).isEqualTo(200);
        JsonNode templates = JSON.readTree(text(list));
        assertThat(templates.findValuesAsString("name")).contains("filtrer-parquet-s3", "moyenne-par-groupe-s3");
        assertThat(templates.get(0).path("latest_version").asString("")).isEqualTo("1.0.0");

        EntityExchangeResult<byte[]> versions = call("GET", "/api/v1/templates/filtrer-parquet-s3/versions", alice, TENANT_A, null);
        assertThat(versions.getStatus().value()).isEqualTo(200);
        assertThat(text(versions)).isEqualTo("[\"1.0.0\"]");

        EntityExchangeResult<byte[]> metadata = call("GET", "/api/v1/templates/filtrer-parquet-s3/versions/1.0.0", alice, TENANT_A, null);
        assertThat(metadata.getStatus().value()).isEqualTo(200);
        List<String> parameters = new java.util.ArrayList<>();
        JSON.readTree(text(metadata)).path("parameters").forEach(p -> parameters.add(p.path("name").asString("")));
        assertThat(parameters).containsExactly("bucket", "input_path", "structure", "column", "value", "output_path");

        EntityExchangeResult<byte[]> render = call("POST", "/api/v1/renders/filtrer-parquet-s3/versions/1.0.0", alice, TENANT_A, VALUES);
        assertThat(render.getStatus().value()).as(text(render)).isEqualTo(201);
        JsonNode dag = JSON.readTree(text(render));
        assertThat(dag.path("tasks").get(0).path("params").path("connector").path("options").path("bucket").asString("")).isEqualTo("energie-demo");
        assertThat(dag.path("tasks").get(0).path("params").path("structure").isArray()).isTrue();
        assertThat(text(render)).doesNotContain("{{");

        assertThat(call("POST", "/api/v1/renders/filtrer-parquet-s3/versions/1.0.0", alice, TENANT_A, "{\"bucket\":\"b\"}").getStatus().value())
                .as("valeurs manquantes").isEqualTo(400);
        for (String uri : List.of("/api/v1/templates/inconnu/versions", "/api/v1/templates/filtrer-parquet-s3/versions/9.9.9")) {
            EntityExchangeResult<byte[]> missing = call("GET", uri, alice, TENANT_A, null);
            assertThat(missing.getStatus().value()).as(uri).isEqualTo(404);
            assertThat(text(missing)).contains("TEMPLATE_NOT_FOUND");
        }
        assertThat(call("POST", "/api/v1/renders/inconnu/versions/1.0.0", alice, TENANT_A, VALUES).getStatus().value()).isEqualTo(404);
    }

    @Test
    @DisplayName("galerie : le Tenant Member lit mais ne rend pas ; sans affectation, tout est refusé (403)")
    void galleryPermissions() {
        String dora = FullContext.userToken(FullContext.REALM_A, "sub-d");
        assertThat(call("GET", "/api/v1/templates", dora, TENANT_A, null).getStatus().value()).isEqualTo(200);
        assertThat(call("GET", "/api/v1/templates/moyenne-par-groupe-s3/versions", dora, TENANT_A, null).getStatus().value()).isEqualTo(200);
        assertThat(call("GET", "/api/v1/templates/moyenne-par-groupe-s3/versions/1.0.0", dora, TENANT_A, null).getStatus().value()).isEqualTo(200);
        assertThat(call("POST", "/api/v1/renders/filtrer-parquet-s3/versions/1.0.0", dora, TENANT_A, VALUES).getStatus().value())
                .as("Tenant Member sans /lowcode/execute").isEqualTo(403);

        String eve = FullContext.userToken(FullContext.REALM_A, "sub-e");
        assertThat(call("POST", "/api/v1/renders/filtrer-parquet-s3/versions/1.0.0", eve, TENANT_A, VALUES).getStatus().value())
                .as("Tenant Developer").isEqualTo(201);

        String carole = FullContext.userToken(FullContext.REALM_A, "sub-c");
        for (String uri : List.of("/api/v1/templates", "/api/v1/templates/filtrer-parquet-s3/versions",
                "/api/v1/templates/filtrer-parquet-s3/versions/1.0.0", "/api/v1/templates/inconnu/versions")) {
            EntityExchangeResult<byte[]> r = call("GET", uri, carole, TENANT_A, null);
            assertThat(r.getStatus().value()).as(uri).isEqualTo(403);
            assertThat(text(r)).as(uri).contains("UNAUTHORIZED").doesNotContain("filtrer");
        }
        // Le droit passe avant l'existence : un gabarit inconnu ne se distingue pas d'un existant.
        assertThat(call("POST", "/api/v1/renders/filtrer-parquet-s3/versions/1.0.0", carole, TENANT_A, VALUES).getStatus().value()).isEqualTo(403);
        assertThat(call("POST", "/api/v1/renders/inconnu/versions/1.0.0", carole, TENANT_A, "{}").getStatus().value()).isEqualTo(403);
    }

    @Test
    @DisplayName("galerie et actions : un jeton du realm B présenté au locataire A est refusé (401)")
    void anotherTenantIsRefused() {
        String bob = FullContext.userToken(FullContext.REALM_B, "sub-b");
        assertThat(call("GET", "/api/v1/templates", bob, TENANT_A, null).getStatus().value()).isEqualTo(401);
        assertThat(call("GET", "/api/v1/templates/filtrer-parquet-s3/versions", bob, TENANT_A, null).getStatus().value()).isEqualTo(401);
        assertThat(call("GET", "/api/v1/templates/filtrer-parquet-s3/versions/1.0.0", bob, TENANT_A, null).getStatus().value()).isEqualTo(401);
        assertThat(call("POST", "/api/v1/renders/filtrer-parquet-s3/versions/1.0.0", bob, TENANT_A, VALUES).getStatus().value()).isEqualTo(401);
        assertThat(call("GET", "/api/v1/tasks/actions", bob, TENANT_A, null).getStatus().value()).isEqualTo(401);
        assertThat(call("POST", "/api/v1/tasks/actions", bob, TENANT_A,
                "{\"type\":\"verify\",\"language\":\"pandas\",\"dag\":" + DAG + "}").getStatus().value()).isEqualTo(401);
        assertThat(this.received).isEmpty();
        // Dans SON locataire, bob (Tenant Administrator de B) lit la même galerie : elle est globale.
        assertThat(call("GET", "/api/v1/templates", bob, FullContext.TENANT_B, null).getStatus().value()).isEqualTo(200);
    }

    @Test
    @DisplayName("actions : la liste, verify (rapport du moteur) et code (archive) ; refus avant le moteur")
    void taskActions() {
        String alice = FullContext.userToken(FullContext.REALM_A, "sub-a");
        EntityExchangeResult<byte[]> list = call("GET", "/api/v1/tasks/actions", alice, TENANT_A, null);
        assertThat(list.getStatus().value()).isEqualTo(200);
        assertThat(JSON.readTree(text(list)).findValuesAsString("type")).containsExactly("code", "verify");

        EntityExchangeResult<byte[]> verify = call("POST", "/api/v1/tasks/actions", alice, TENANT_A,
                "{\"type\":\"verify\",\"language\":\"pandas\",\"dag\":" + DAG + "}");
        assertThat(verify.getStatus().value()).as(text(verify)).isEqualTo(200);
        assertThat(text(verify)).isEqualTo("[{\"r\":[{\"name\":\"c\",\"type\":\"str\"}]},[\"pandas\",\"pyspark\"]]");

        EntityExchangeResult<byte[]> code = call("POST", "/api/v1/tasks/actions", alice, TENANT_A,
                "{\"type\":\"code\",\"language\":\"pyspark\",\"dag\":" + DAG + "}");
        assertThat(code.getStatus().value()).as(text(code)).isEqualTo(200);
        assertThat(text(code)).isEqualTo("PK-archive-simulee");
        assertThat(code.getResponseHeaders().getContentType().toString()).isEqualTo("application/zip");
        // verify, puis code (validé AVANT d'être traduit) : trois appels, chacun avec le langage du moteur.
        assertThat(this.received).hasSize(3);
        assertThat(this.received.get(2)).contains("\"type\":\"code\"").contains("\"language\":\"pyspark\"");

        this.received.clear();
        assertThat(call("POST", "/api/v1/tasks/actions", alice, TENANT_A, "{\"type\":\"user\",\"language\":\"pandas\",\"dag\":" + DAG + "}")
                .getStatus().value()).as("action inconnue").isEqualTo(400);
        assertThat(call("POST", "/api/v1/tasks/actions", alice, TENANT_A, "{\"type\":\"code\",\"language\":\"ray\",\"dag\":" + DAG + "}")
                .getStatus().value()).as("langage que le moteur ne génère pas").isEqualTo(400);

        String dora = FullContext.userToken(FullContext.REALM_A, "sub-d");
        assertThat(call("GET", "/api/v1/tasks/actions", dora, TENANT_A, null).getStatus().value()).as("Tenant Member lit").isEqualTo(200);
        assertThat(call("POST", "/api/v1/tasks/actions", dora, TENANT_A, "{\"type\":\"verify\",\"language\":\"pandas\",\"dag\":" + DAG + "}")
                .getStatus().value()).as("Tenant Member sans /lowcode/execute").isEqualTo(403);
        String carole = FullContext.userToken(FullContext.REALM_A, "sub-c");
        assertThat(call("GET", "/api/v1/tasks/actions", carole, TENANT_A, null).getStatus().value()).isEqualTo(403);
        assertThat(call("POST", "/api/v1/tasks/actions", carole, TENANT_A, "{\"type\":\"code\",\"language\":\"pandas\",\"dag\":" + DAG + "}")
                .getStatus().value()).isEqualTo(403);
        assertThat(this.received).as("aucune requête refusée n'atteint le moteur").isEmpty();
    }
}
