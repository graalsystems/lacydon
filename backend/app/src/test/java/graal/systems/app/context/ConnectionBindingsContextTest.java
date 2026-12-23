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

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ADR 0109 in the REAL context: a job BINDS connections of its project ({@code options.connection_bindings}).
 * The write rejects a connection of another project or of another tenant, a prefix outside the pattern or reserved (400
 * {@code JOB_INVALID}) and reads the binding back as is; at launch, the job's IDENTITY without {@code /secret/read} on
 * the connection secret is refused (400 {@code RUN_CONNECTION_INVALID}) before any Kubernetes object, even when launched
 * by a tenant administrator.
 */
class ConnectionBindingsContextTest extends FullContextTest {

    static final MediaType JOB = MediaType.parseMediaType("application/vnd.graal.systems.v1.job+json");
    static final MediaType RUN = MediaType.parseMediaType("application/vnd.graal.systems.v1.jobrun+json");

    private final ObjectMapper json = new ObjectMapper();
    /**
     * A THROWAWAY tenant (like RunQuotaDefaultContextTest): the runs that other classes leave in tenant
     * A exhaust its vCPU quota, and the quota refusal would come before that of the binding.
     */
    private final String suffix = UUID.randomUUID().toString().substring(0, 8);
    private final String tenant = "cb-" + this.suffix;
    private final String realm = "cb-realm-" + this.suffix;
    private final String identity = "cb-identity-" + this.suffix;
    private final String project = "cb-project-" + this.suffix;
    private final String other = "cb-other-" + this.suffix;
    private final String infrastructure = "cb-infra-" + this.suffix;

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
        String t = "'" + this.tenant + "'";
        FullContext.sql(
                "insert into s_tenant.tenant(id, type, name, realm, sku, email, description, metadata, created, updated) values "
                        + "(" + t + ", 'standard', 'Tenant 0109', '" + this.realm + "', 'free', 'cb@graal.test', 'adr 0109', '{}', now(), now())",
                "insert into s_iam.\"user\"(id, tenant_id, remote_user_id, username, password, email, locked, created, updated) values "
                        + "('" + this.tenant + "-admin', " + t + ", 'sub-" + this.tenant + "', 'admin-cb', '***', 'admin-cb@graal.test', false, now(), now())",
                // Tenant Administrator (CommonRoles.TENANT_ADMINISTRATOR) of ITS tenant: she launches the job.
                "insert into s_iam.role_assignment(id, tenant_id, role_id, principal_id, principal_type, resource_id, resource_type, created, updated) values "
                        + "('" + this.tenant + "-ra', " + t + ", '0000-0000-0000-0001', '" + this.tenant + "-admin', 'user', " + t + ", 'tenant', now(), now())",
                // A project reader (CommonRoles.PROJECT_READER): reads the job, does not edit it.
                "insert into s_iam.\"user\"(id, tenant_id, remote_user_id, username, password, email, locked, created, updated) values "
                        + "('" + this.tenant + "-reader', " + t + ", 'sub-reader-" + this.tenant + "', 'reader-cb', '***', 'reader-cb@graal.test', false, now(), now())",
                "insert into s_iam.role_assignment(id, tenant_id, role_id, principal_id, principal_type, resource_id, resource_type, created, updated) values "
                        + "('" + this.tenant + "-ra-reader', " + t + ", '0000-0000-0000-0007', '" + this.tenant + "-reader', 'user', '"
                        + this.project + "', 'project', now(), now())",
                // The job identity: NO assignment, therefore no /secret/read.
                "insert into s_iam.identity(id, tenant_id, type, name, description, secret, created, updated, labels, metadata, locked) values "
                        + "('" + this.identity + "', " + t + ", 'internal', 'runner 0109', 'test identity', 'test-secret', now(), now(), '{}', '{}', false)",
                "insert into s_system.project(id, tenant_id, name, description, scope, created, updated, locked, favorite, badge, owner) values "
                        + "('" + this.project + "', " + t + ", 'Linked project', 'adr 0109', 'user', now(), now(), false, false, '#0a0a0a', '" + this.tenant + "-admin'), "
                        + "('" + this.other + "', " + t + ", 'Other project', 'adr 0109', 'user', now(), now(), false, false, '#0a0a0a', '" + this.tenant + "-admin')",
                "insert into s_system.instance_type(id, cpus, family, generation, gpus, memory, storage) values "
                        + "('cb-s', 1, 'cb', 1, 0, '2048MB', '10240MB') on conflict do nothing",
                // "admin" target: nobody watches it, no cluster is reached (see FullContext).
                "insert into s_system.infrastructure(id, tenant_id, type, location, country, name, description, target, labels, "
                        + "created, updated, allowed_instance_types, metadata, locked) values "
                        + "('" + this.infrastructure + "', " + t + ", 'private', 'eu-west-3', 'FR', 'Infrastructure 0109', "
                        + "'adr 0109', '{\"type\":\"admin\"}', '{}', now(), now(), '[]', '{}', false)");
    }

    @AfterEach
    void clean() {
        String t = "'" + this.tenant + "'";
        FullContext.sql(
                "delete from s_system.run where tenant_id = " + t,
                "delete from s_system.job where tenant_id = " + t,
                "delete from s_system.data_connection where tenant_id = " + t,
                "delete from s_system.data_connection where project_id = 'c7-project-b' and name like 'cb-%'",
                "delete from s_system.secret where tenant_id = " + t,
                "delete from s_system.infrastructure where tenant_id = " + t,
                "delete from s_system.project where tenant_id = " + t,
                "delete from s_iam.role_assignment where tenant_id = " + t,
                "delete from s_iam.identity where tenant_id = " + t,
                "delete from s_iam.\"user\" where tenant_id = " + t,
                "delete from s_tenant.tenant where id = " + t);
    }

    private String alice() {
        return FullContext.userToken(this.realm, "sub-" + this.tenant);
    }

    private static String bob() {
        return FullContext.userToken(FullContext.REALM_B, "sub-b");
    }

    private EntityExchangeResult<String> call(HttpMethod method, String uri, String token, String tenant, MediaType type, String body) {
        var spec = this.client.method(method).uri("/api/v1" + uri)
                .header("Authorization", "Bearer " + token).header("X-Tenant", tenant)
                .accept(MediaType.ALL);
        return (body == null ? spec : spec.contentType(type).bodyValue(body)).exchange().expectBody(String.class).returnResult();
    }

    private JsonNode body(EntityExchangeResult<String> r) {
        return this.json.readTree(r.getResponseBody() == null ? "null" : r.getResponseBody());
    }

    private String code(EntityExchangeResult<String> r) {
        JsonNode node = body(r);
        return node != null && node.has("code") ? node.get("code").asString() : "";
    }

    private String connection(String project, String token, String tenant, String body) {
        EntityExchangeResult<String> r = call(HttpMethod.POST, "/projects/" + project + "/connections", token, tenant, MediaType.APPLICATION_JSON, body);
        assertThat(r.getStatus().value()).as(r.getResponseBody()).isEqualTo(201);
        return body(r).get("id").asString();
    }

    /**
     * A database of the project, with a secret bound to the project and to its destination (created through the
     *     API, sealed).
     */
    private String database() {
        String data = Base64.getEncoder().encodeToString("password-0109".getBytes(StandardCharsets.UTF_8));
        EntityExchangeResult<String> s = call(HttpMethod.POST, "/secrets", alice(), this.tenant,
                MediaType.parseMediaType("application/vnd.graal.systems.v1.secret+json"),
                "{\"name\":\"cb-" + UUID.randomUUID() + "\",\"data\":\"" + data + "\",\"labels\":{\"graal.systems/project\":\""
                        + this.project + "\",\"lowcode-host\":\"pg.example.com:5432\"}}");
        assertThat(s.getStatus().value()).as(s.getResponseBody()).isEqualTo(201);
        return connection(this.project, alice(), this.tenant, "{\"name\":\"cb-base\",\"type\":\"postgresql\",\"host\":\"pg.example.com\","
                + "\"database\":\"analytics\",\"username\":\"dbt\",\"secret_id\":\"" + body(s).get("id").asString() + "\"}");
    }

    private EntityExchangeResult<String> createJob(String bindings) {
        return call(HttpMethod.POST, "/projects/" + this.project + "/jobs", alice(), this.tenant, JOB,
                "{\"name\":\"cb-job-" + UUID.randomUUID() + "\",\"identity_id\":\"" + this.identity + "\","
                        + "\"options\":{\"type\":\"bash\",\"instance_type\":\"cb-s\",\"lines\":[\"env\"],\"connection_bindings\":" + bindings + "}}");
    }

    private static String binding(String connectionId, String role, String prefix) {
        return "{\"connection_id\":\"" + connectionId + "\",\"role\":\"" + role + "\",\"prefix\":\"" + prefix + "\"}";
    }

    @Test
    @DisplayName("write: binding read back as is; connection of another project, of another tenant, invalid or reserved prefix → 400 JOB_INVALID")
    void writeRules() {
        String base = database();
        EntityExchangeResult<String> created = createJob("[" + binding(base, "destination", "DESTINATION__POSTGRES") + "]");
        assertThat(created.getStatus().value()).as(created.getResponseBody()).isIn(200, 201);
        JsonNode stored = body(call(HttpMethod.GET, "/jobs/" + body(created).get("id").asString(), alice(), this.tenant, JOB, null)).get("options");
        JsonNode bound = stored.get("connection_bindings");
        assertThat(bound.size()).isEqualTo(1);
        assertThat(bound.get(0).get("connection_id").asString()).isEqualTo(base);
        assertThat(bound.get(0).get("role").asString()).isEqualTo("destination");
        assertThat(bound.get(0).get("prefix").asString()).isEqualTo("DESTINATION__POSTGRES");
        assertThat(stored.path("connections").isEmpty()).as("a binding does not rewrite options.connections").isTrue();
        // Without a binding, the field does not appear (NON_EMPTY: the previous response, byte for byte).
        EntityExchangeResult<String> unbound = createJob("[]");
        assertThat(unbound.getStatus().value()).as(unbound.getResponseBody()).isIn(200, 201);
        assertThat(body(call(HttpMethod.GET, "/jobs/" + body(unbound).get("id").asString(), alice(), this.tenant, JOB, null))
                .get("options").has("connection_bindings")).isFalse();

        String elsewhere = connection(this.other, alice(), this.tenant,
                "{\"name\":\"cb-api\",\"type\":\"http\",\"base_url\":\"https://api.example.com\",\"auth_type\":\"none\"}");
        String foreign = connection("c7-project-b", bob(), FullContext.TENANT_B,
                "{\"name\":\"cb-api-b\",\"type\":\"http\",\"base_url\":\"https://api.example.com\",\"auth_type\":\"none\"}");
        for (String refused : new String[]{binding(elsewhere, "source", "API"), binding(foreign, "source", "API"),
                binding(base, "source", "minuscule"), binding(base, "source", "AWS"), binding(base, "read", "PG"),
                binding(base, "source", "PG") + "," + binding(base, "destination", "PG_COPY")}) {
            EntityExchangeResult<String> r = createJob("[" + refused + "]");
            assertThat(r.getStatus().value()).as(refused + " → " + r.getResponseBody()).isEqualTo(400);
            assertThat(code(r)).as(r.getResponseBody()).isEqualTo("JOB_INVALID");
            assertThat(r.getResponseBody()).contains("connection_bindings");
        }
        assertThat(FullContext.queryString("select count(*)::text from s_system.job where project_id = '" + this.project + "'"))
                .as("only the two valid jobs are written").isEqualTo("2");
    }

    @Test
    @DisplayName("PATCH by a project reader: 403 for the edit permission BEFORE any read of the bound connections (not 400 JOB_INVALID)")
    void bindingsAreReadAfterTheEditRight() {
        EntityExchangeResult<String> created = createJob("[]");
        assertThat(created.getStatus().value()).as(created.getResponseBody()).isIn(200, 201);
        String job = body(created).get("id").asString();
        String elsewhere = connection(this.other, alice(), this.tenant,
                "{\"name\":\"cb-api\",\"type\":\"http\",\"base_url\":\"https://api.example.com\",\"auth_type\":\"none\"}");
        String reader = FullContext.userToken(this.realm, "sub-reader-" + this.tenant);
        assertThat(call(HttpMethod.GET, "/jobs/" + job, reader, this.tenant, JOB, null).getStatus().value())
                .as("the reader reads the job").isEqualTo(200);
        String patch = "[{\"op\":\"add\",\"path\":\"/options/connection_bindings\",\"value\":[" + binding(elsewhere, "source", "API") + "]}]";
        EntityExchangeResult<String> r = call(HttpMethod.PATCH, "/jobs/" + job, reader, this.tenant,
                MediaType.parseMediaType("application/json-patch+json"), patch);
        assertThat(r.getStatus().value()).as(r.getResponseBody()).isEqualTo(403);
        assertThat(r.getResponseBody()).doesNotContain("connection_bindings").doesNotContain(elsewhere);
        // The same PATCH by the administrator: it is indeed the binding that is refused, after the permission.
        EntityExchangeResult<String> admin = call(HttpMethod.PATCH, "/jobs/" + job, alice(), this.tenant,
                MediaType.parseMediaType("application/json-patch+json"), patch);
        assertThat(admin.getStatus().value()).as(admin.getResponseBody()).isEqualTo(400);
        assertThat(code(admin)).isEqualTo("JOB_INVALID");
    }

    @Test
    @DisplayName("launch: the job's identity has no /secret/read on the connection's secret → 400 RUN_CONNECTION_INVALID, even when launched by the administrator")
    void launchIsDecidedByTheIdentityOfTheJob() {
        String base = database();
        EntityExchangeResult<String> created = createJob("[" + binding(base, "source", "SOURCE_PG") + "]");
        assertThat(created.getStatus().value()).as(created.getResponseBody()).isIn(200, 201);
        String job = body(created).get("id").asString();

        EntityExchangeResult<String> run = call(HttpMethod.POST, "/jobs/" + job + "/runs", alice(), this.tenant, RUN,
                "{\"infrastructure_id\":\"" + this.infrastructure + "\"}");
        assertThat(run.getStatus().value()).as(run.getResponseBody()).isEqualTo(400);
        assertThat(code(run)).as(run.getResponseBody()).isEqualTo("RUN_CONNECTION_INVALID");
        assertThat(run.getResponseBody()).contains("connection_bindings[0]").contains("/secret/read").contains(this.identity)
                .doesNotContain("password-0109");
    }
}
