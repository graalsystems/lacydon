package graal.systems.app.context;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.EntityExchangeResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code GET /connections/egress-flows} (2026-11-06) in the REAL context: the outbound flows opened by the
 * connections of ALL the projects the caller reads, with the jobs that name or bind them. A tenant
 * administrator sees both projects; a reader of ONE project only sees that one; a member without assignment
 * receives an empty list (not a 403: the route is a filtered list, like {@code GET /projects}).
 */
class ConnectionEgressContextTest extends FullContextTest {

    static final MediaType JOB = MediaType.parseMediaType("application/vnd.graal.systems.v1.job+json");

    private final ObjectMapper json = new ObjectMapper();
    private final String suffix = UUID.randomUUID().toString().substring(0, 8);
    private final String tenant = "ce-" + this.suffix;
    private final String realm = "ce-realm-" + this.suffix;
    private final String project = "ce-project-" + this.suffix;
    private final String other = "ce-other-" + this.suffix;

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
        String t = "'" + this.tenant + "'";
        FullContext.sql(
                "insert into s_tenant.tenant(id, type, name, realm, sku, email, description, metadata, created, updated) values "
                        + "(" + t + ", 'standard', 'Tenant flux', '" + this.realm + "', 'free', 'ce@graal.test', 'flux', '{}', now(), now())",
                "insert into s_iam.\"user\"(id, tenant_id, remote_user_id, username, password, email, locked, created, updated) values "
                        + "('" + this.tenant + "-admin', " + t + ", 'sub-" + this.tenant + "', 'admin-ce', '***', 'admin-ce@graal.test', false, now(), now()), "
                        + "('" + this.tenant + "-reader', " + t + ", 'sub-reader-" + this.tenant + "', 'reader-ce', '***', 'reader-ce@graal.test', false, now(), now()), "
                        + "('" + this.tenant + "-without', " + t + ", 'sub-without-" + this.tenant + "', 'without-ce', '***', 'without-ce@graal.test', false, now(), now())",
                // Tenant Administrator (CommonRoles.TENANT_ADMINISTRATOR); Project Reader (0007) on the ONLY linked project.
                "insert into s_iam.role_assignment(id, tenant_id, role_id, principal_id, principal_type, resource_id, resource_type, created, updated) values "
                        + "('" + this.tenant + "-ra', " + t + ", '0000-0000-0000-0001', '" + this.tenant + "-admin', 'user', " + t + ", 'tenant', now(), now()), "
                        + "('" + this.tenant + "-ra-reader', " + t + ", '0000-0000-0000-0007', '" + this.tenant + "-reader', 'user', '"
                        + this.project + "', 'project', now(), now())",
                "insert into s_system.project(id, tenant_id, name, description, scope, created, updated, locked, favorite, badge, owner) values "
                        + "('" + this.project + "', " + t + ", 'Energy', 'flux', 'user', now(), now(), false, false, '#0a0a0a', '" + this.tenant + "-admin'), "
                        + "('" + this.other + "', " + t + ", 'Weather', 'flux', 'user', now(), now(), false, false, '#0a0a0a', '" + this.tenant + "-admin')",
                "insert into s_system.instance_type(id, cpus, family, generation, gpus, memory, storage) values "
                        + "('ce-s', 1, 'ce', 1, 0, '2048MB', '10240MB') on conflict do nothing");
    }

    @AfterEach
    void clean() {
        String t = "'" + this.tenant + "'";
        FullContext.sql(
                "delete from s_system.job where tenant_id = " + t,
                "delete from s_system.data_connection where tenant_id = " + t,
                "delete from s_system.project where tenant_id = " + t,
                "delete from s_iam.role_assignment where tenant_id = " + t,
                "delete from s_iam.\"user\" where tenant_id = " + t,
                "delete from s_tenant.tenant where id = " + t);
    }

    private String token(String subject) {
        return FullContext.userToken(this.realm, subject);
    }

    private String alice() {
        return token("sub-" + this.tenant);
    }

    private EntityExchangeResult<String> call(HttpMethod method, String uri, String token, MediaType type, String body) {
        return call(this.tenant, method, uri, token, type, body);
    }

    private EntityExchangeResult<String> call(String tenantId, HttpMethod method, String uri, String token, MediaType type, String body) {
        var spec = this.client.method(method).uri("/api/v1" + uri)
                .header("Authorization", "Bearer " + token).header("X-Tenant", tenantId)
                .accept(MediaType.ALL);
        return (body == null ? spec : spec.contentType(type).bodyValue(body)).exchange().expectBody(String.class).returnResult();
    }

    private JsonNode body(EntityExchangeResult<String> r) {
        return this.json.readTree(r.getResponseBody() == null ? "null" : r.getResponseBody());
    }

    private String connection(String project, String name, String url) {
        EntityExchangeResult<String> r = call(HttpMethod.POST, "/projects/" + project + "/connections", alice(), MediaType.APPLICATION_JSON,
                "{\"name\":\"" + name + "\",\"type\":\"http\",\"base_url\":\"" + url + "\",\"auth_type\":\"none\"}");
        assertThat(r.getStatus().value()).as(r.getResponseBody()).isEqualTo(201);
        return body(r).get("id").asString();
    }

    private List<String> ids(JsonNode flows) {
        List<String> ids = new ArrayList<>();
        flows.forEach(f -> ids.add(f.get("connection_id").asString()));
        return ids;
    }

    private EntityExchangeResult<String> flows(String token) {
        return call(HttpMethod.GET, "/connections/egress-flows", token, null, null);
    }

    @Test
    @DisplayName("administrator: both projects, FQDN:443 destinations, the job that cites the connection; reader: their project; without an assignment: []")
    void flowsFollowTheReadRights() {
        String odre = connection(this.project, "api-odre", "https://odre.opendatasoft.com");
        String weather = connection(this.other, "meteo-france", "https://public-api.meteofrance.fr");
        EntityExchangeResult<String> job = call(HttpMethod.POST, "/projects/" + this.project + "/jobs", alice(), JOB,
                "{\"name\":\"export-hebdo\",\"options\":{\"type\":\"bash\",\"instance_type\":\"ce-s\",\"lines\":[\"env\"]}}");
        assertThat(job.getStatus().value()).as(job.getResponseBody()).isIn(200, 201);
        String jobId = body(job).get("id").asString();
        // Naming an `http` connection (exact name on 443) requires Cilium at write time (501 `run-egress/fqdn`),
        // absent from the harness: the reference is set in the database, as it is on an installation where Cilium is
        // armed.
        FullContext.sql("update s_system.job set options = (options::jsonb || '{\"connections\":[\"" + odre
                + "\"]}'::jsonb)::text where id = '" + jobId + "'");

        EntityExchangeResult<String> admin = flows(alice());
        assertThat(admin.getStatus().value()).as(admin.getResponseBody()).isEqualTo(200);
        assertThat(admin.getResponseHeaders().getContentType().toString()).startsWith("application/vnd.graal.systems.v1.connection+json");
        JsonNode all = body(admin);
        assertThat(ids(all)).as("Energy before Weather").containsExactly(odre, weather);
        JsonNode first = all.get(0);
        assertThat(first.get("connection_name").asString()).isEqualTo("api-odre");
        assertThat(first.get("connection_type").asString()).isEqualTo("http");
        assertThat(first.get("project_id").asString()).isEqualTo(this.project);
        assertThat(first.get("destinations").get(0).get("kind").asString()).isEqualTo("fqdn");
        assertThat(first.get("destinations").get(0).get("host").asString()).isEqualTo("odre.opendatasoft.com");
        assertThat(first.get("destinations").get(0).get("port").asInt()).isEqualTo(443);
        assertThat(first.get("jobs").get(0).get("job_id").asString()).isEqualTo(jobId);
        assertThat(first.get("jobs").get(0).get("job_name").asString()).isEqualTo("export-hebdo");
        assertThat(first.get("jobs").get(0).get("cited").asBoolean()).isTrue();
        assertThat(all.get(1).has("jobs")).as("no job: field absent (NON_EMPTY)").isFalse();

        JsonNode reader = body(flows(token("sub-reader-" + this.tenant)));
        assertThat(ids(reader)).as("the reader of Energy only").containsExactly(odre);
        // Project Reader (0007) carries `/project/read` without `/job/read`: the connection is visible, the job that
        // names it is not named (same rule as GET /jobs).
        assertThat(reader.get(0).has("jobs")).as("the job is not named without /job/read").isFalse();

        EntityExchangeResult<String> none = flows(token("sub-without-" + this.tenant));
        assertThat(none.getStatus().value()).as(none.getResponseBody()).isEqualTo(200);
        assertThat(body(none).isEmpty()).as(none.getResponseBody()).isTrue();
    }

    @Test
    @DisplayName("two tenants: B's connections do not appear in A; a token of A presented to B is refused (401)")
    void flowsStayInsideTheirTenant() {
        String bob = FullContext.userToken(FullContext.REALM_B, "sub-b");
        EntityExchangeResult<String> created = call(FullContext.TENANT_B, HttpMethod.POST, "/projects/c7-project-b/connections", bob,
                MediaType.APPLICATION_JSON, "{\"name\":\"api-b-" + this.suffix + "\",\"type\":\"http\",\"base_url\":\"https://b.example.org\",\"auth_type\":\"none\"}");
        assertThat(created.getStatus().value()).as(created.getResponseBody()).isEqualTo(201);
        String ofB = body(created).get("id").asString();
        try {
            String ofA = connection(this.project, "api-odre", "https://odre.opendatasoft.com");

            List<String> seenByA = ids(body(flows(alice())));
            assertThat(seenByA).contains(ofA).doesNotContain(ofB);

            EntityExchangeResult<String> asB = call(FullContext.TENANT_B, HttpMethod.GET, "/connections/egress-flows", bob, null, null);
            assertThat(asB.getStatus().value()).as(asB.getResponseBody()).isEqualTo(200);
            assertThat(ids(body(asB))).contains(ofB).doesNotContain(ofA);

            EntityExchangeResult<String> crossed = call(FullContext.TENANT_B, HttpMethod.GET, "/connections/egress-flows", alice(), null, null);
            assertThat(crossed.getStatus().value()).as(crossed.getResponseBody()).isEqualTo(401);
        } finally {
            FullContext.sql("delete from s_system.data_connection where id = '" + ofB + "'");
        }
    }
}
