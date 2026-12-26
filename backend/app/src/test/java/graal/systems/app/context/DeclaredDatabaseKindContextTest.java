package graal.systems.app.context;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.example.addon.SampleDatabaseKind;
import graal.systems.core.extension.DatabaseKind;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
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
 * ADR 0140 in the real context, a module's kind installed: the list of kinds, a connection and a warehouse of that
 * kind through the API, the refusals, and a connection whose kind is no longer declared.
 */
@Import(DeclaredDatabaseKindContextTest.Module.class)
class DeclaredDatabaseKindContextTest extends FullContextTest {

    static final String FELIX = "kind-user-f";
    /** A second kind, so that a change from one known kind to another can be tried. */
    static final String OTHER = "sample-other";

    /** What an add-on module would contribute. */
    @TestConfiguration(proxyBeanMethods = false)
    static class Module {
        @Bean
        DatabaseKind sampleDatabaseKind() {
            return SampleDatabaseKind.mariadb();
        }

        @Bean
        DatabaseKind otherDatabaseKind() {
            return SampleDatabaseKind.mariadb().withId(OTHER);
        }
    }

    private final ObjectMapper json = new ObjectMapper();
    private String project;

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
        this.project = "kind-project-" + UUID.randomUUID();
        FullContext.sql(
                "insert into s_iam.\"user\"(id, tenant_id, remote_user_id, username, password, email, locked, created, updated) values "
                        + "('" + FELIX + "', '" + FullContext.TENANT_A + "', 'sub-f-kind', 'felix-kind', '***************', 'felix-kind@graal.test', false, now(), now()) "
                        + "on conflict do nothing",
                "insert into s_system.project(id, tenant_id, name, description, scope, created, updated, locked, favorite, badge, owner) values "
                        + "('" + this.project + "', '" + FullContext.TENANT_A + "', 'Kinds', 'kinds', 'user', now(), now(), false, false, '#0a0a0a', 'c7-user-a')",
                "insert into s_iam.role_assignment(id, tenant_id, role_id, principal_id, principal_type, resource_id, resource_type, created, updated) values "
                        + "('" + UUID.randomUUID() + "', '" + FullContext.TENANT_A + "', '0000-0000-0000-0007', '" + FELIX + "', 'user', '" + this.project + "', 'project', now(), now())");
    }

    private static String alice() {
        return FullContext.userToken(FullContext.REALM_A, "sub-a");
    }

    private EntityExchangeResult<String> call(HttpMethod method, String uri, String token, String type, String body) {
        var spec = this.client.method(method).uri("/api/v1" + uri).header("X-Tenant", FullContext.TENANT_A).accept(MediaType.ALL);
        if (token != null) {
            spec = spec.header("Authorization", "Bearer " + token);
        }
        return (body == null ? spec : spec.contentType(MediaType.parseMediaType(type)).bodyValue(body)).exchange()
                .expectBody(String.class).returnResult();
    }

    private EntityExchangeResult<String> get(String uri) {
        return call(HttpMethod.GET, uri, alice(), null, null);
    }

    private JsonNode body(EntityExchangeResult<String> r) {
        return this.json.readTree(r.getResponseBody() == null ? "null" : r.getResponseBody());
    }

    private String secret(String destination) {
        String data = Base64.getEncoder().encodeToString("xxxxxxxx".getBytes(StandardCharsets.UTF_8));
        EntityExchangeResult<String> r = call(HttpMethod.POST, "/secrets", alice(), "application/vnd.graal.systems.v1.secret+json",
                "{\"name\":\"kind-" + UUID.randomUUID() + "\",\"data\":\"" + data + "\",\"labels\":{\"graal.systems/project\":\""
                        + this.project + "\",\"lowcode-host\":\"" + destination + "\"}}");
        assertThat(r.getStatus().value()).as(r.getResponseBody()).isEqualTo(201);
        return body(r).get("id").asString();
    }

    private EntityExchangeResult<String> createConnection(String token, String kind, String secret) {
        return call(HttpMethod.POST, "/projects/" + this.project + "/connections", token, "application/json",
                "{\"name\":\"sales\",\"type\":\"module\",\"kind\":\"" + kind + "\",\"host\":\"db.example.com\",\"username\":\"reader\","
                        + "\"secret_id\":\"" + secret + "\"}");
    }

    @Test
    @DisplayName("GET /connections/kinds: any member of the tenant; nobody else")
    void kinds() {
        EntityExchangeResult<String> r = call(HttpMethod.GET, "/connections/kinds", FullContext.userToken(FullContext.REALM_A, "sub-c"), null, null);
        assertThat(r.getStatus().value()).as(r.getResponseBody()).isEqualTo(200);
        assertThat(body(r).findValuesAsString("id")).containsExactlyInAnyOrder(SampleDatabaseKind.ID, OTHER);
        JsonNode kind = body(r).get(0).get("id").asString().equals(SampleDatabaseKind.ID) ? body(r).get(0) : body(r).get(1);
        assertThat(kind.get("verified").asBoolean()).isFalse();
        assertThat(kind.get("driver_present").asBoolean()).isTrue();
        assertThat(kind.has("driver_instructions")).isFalse();
        assertThat(kind.get("default_port").asInt()).isEqualTo(3307);
        assertThat(kind.get("default_ssl_mode").asString()).isEqualTo("verify");
        assertThat(r.getResponseBody()).as("no address template is published").doesNotContain("jdbc:");

        assertThat(call(HttpMethod.GET, "/connections/kinds", null, null, null).getStatus().value()).isEqualTo(401);
        assertThat(call(HttpMethod.GET, "/connections/kinds", FullContext.userToken(FullContext.REALM_B, "sub-b"), null, null)
                .getStatus().value()).isIn(401, 403);
    }

    @Test
    @DisplayName("a connection of the kind: port written, secret bound to it, permission required; orphaned, it is read and deleted only")
    void connection() {
        EntityExchangeResult<String> elsewhere = createConnection(alice(), SampleDatabaseKind.ID, secret("db.example.com:3306"));
        assertThat(elsewhere.getStatus().value()).as(elsewhere.getResponseBody()).isEqualTo(400);
        String secret = secret("db.example.com:3307");
        assertThat(createConnection(FullContext.userToken(FullContext.REALM_A, "sub-f-kind"), SampleDatabaseKind.ID, secret)
                .getStatus().value()).as("a project reader").isEqualTo(403);
        EntityExchangeResult<String> unknown = createConnection(alice(), "gone", secret);
        assertThat(unknown.getStatus().value()).isEqualTo(400);
        assertThat(unknown.getResponseBody()).contains("CONNECTION_INVALID");

        EntityExchangeResult<String> created = createConnection(alice(), SampleDatabaseKind.ID, secret);
        assertThat(created.getStatus().value()).as(created.getResponseBody()).isEqualTo(201);
        assertThat(body(created).get("kind").asString()).isEqualTo(SampleDatabaseKind.ID);
        assertThat(body(created).get("port").asInt()).isEqualTo(3307);
        String id = body(created).get("id").asString();
        String uri = "/projects/" + this.project + "/connections/" + id;

        // The module is removed: the same thing as a row whose kind nothing declares.
        FullContext.sql("update s_system.data_connection set kind = 'gone' where id = '" + id + "'");
        assertThat(body(get(uri)).get("kind").asString()).isEqualTo("gone");
        assertThat(body(get("/projects/" + this.project + "/connections")).findValuesAsString("id")).contains(id);
        EntityExchangeResult<String> test = call(HttpMethod.POST, uri + "/test", alice(), "application/json", "{}");
        assertThat(test.getStatus().value()).as(test.getResponseBody()).isEqualTo(200);
        assertThat(body(test).get("ok").asBoolean()).isFalse();
        assertThat(body(test).get("message").asString()).contains("not declared by any installed module");
        assertThat(call(HttpMethod.POST, uri + "/inspect", alice(), "application/json", "{}").getStatus().value()).isEqualTo(400);
        assertThat(call(HttpMethod.PATCH, uri, alice(), "application/json-patch+json",
                "[{\"op\":\"add\",\"path\":\"/description\",\"value\":\"x\"}]").getStatus().value()).isEqualTo(400);
        assertThat(call(HttpMethod.DELETE, uri, alice(), null, null).getStatus().value()).isEqualTo(202);
    }

    private JsonNode archive(HttpMethod method, String uri, byte[] archive) {
        EntityExchangeResult<byte[]> r = bytes(method, uri, archive);
        assertThat(r.getStatus().value()).as(new String(r.getResponseBody(), StandardCharsets.UTF_8)).isEqualTo(200);
        return this.json.readTree(r.getResponseBody());
    }

    private EntityExchangeResult<byte[]> bytes(HttpMethod method, String uri, byte[] archive) {
        var spec = this.client.method(method).uri("/api/v1/projects/" + this.project + uri).header("X-Tenant", FullContext.TENANT_A)
                .header("Authorization", "Bearer " + alice()).accept(MediaType.ALL);
        return (archive == null ? spec : spec.contentType(MediaType.parseMediaType("application/zip")).bodyValue(archive)).exchange()
                .expectBody().returnResult();
    }

    /** Reads the plan, then writes it. */
    private JsonNode imported(byte[] archive) {
        String digest = archive(HttpMethod.POST, "/imports/project", archive).get("digest").asString();
        return archive(HttpMethod.POST, "/imports/project?dry_run=false&expected=" + digest, archive);
    }

    @Test
    @DisplayName("a connection of the kind leaves with its project and comes back (ADR 0137); a kind nothing declares is refused by name")
    void leavesWithItsProject() {
        EntityExchangeResult<String> created = createConnection(alice(), SampleDatabaseKind.ID, secret("db.example.com:3307"));
        assertThat(created.getStatus().value()).as(created.getResponseBody()).isEqualTo(201);
        byte[] archive = bytes(HttpMethod.GET, "/export", null).getResponseBody();
        FullContext.sql("update s_system.data_connection set kind = 'gone' where project_id = '" + this.project + "'");
        byte[] orphan = bytes(HttpMethod.GET, "/export", null).getResponseBody();
        FullContext.sql("delete from s_system.data_connection where project_id = '" + this.project + "'");

        JsonNode refused = imported(orphan);
        assertThat(refused.get("complete").asBoolean()).as(refused.toString()).isFalse();
        assertThat(refused.get("items").get(0).get("error").asString()).contains("gone").contains("not declared by any installed module");
        assertThat(body(get("/projects/" + this.project + "/connections")).findValuesAsString("id")).isEmpty();

        assertThat(imported(archive).get("complete").asBoolean()).isTrue();
        JsonNode back = body(get("/projects/" + this.project + "/connections"));
        assertThat(back.findValuesAsString("kind")).containsExactly(SampleDatabaseKind.ID);
        assertThat(back.findValuesAsString("port")).containsExactly("3307");
        JsonNode again = archive(HttpMethod.POST, "/imports/project", archive);
        assertThat(again.get("changes").findValuesAsString("action")).as(again.toString()).containsExactly("unchanged");
    }

    private EntityExchangeResult<String> createWarehouse(String options) {
        return call(HttpMethod.POST, "/datawarehouses", alice(), "application/vnd.graal.systems.v1.datawarehouse+json",
                "{\"name\":\"kind-" + UUID.randomUUID() + "\",\"type\":\"external\",\"username\":\"reader\",\"password\":\"xxxxxxxx\","
                        + "\"options\":" + options + "}");
    }

    @Test
    @DisplayName("an external warehouse of the kind: port written, values checked, the kind cannot be changed")
    void warehouse() {
        String base = "{\"type\":\"module\",\"kind\":\"" + SampleDatabaseKind.ID + "\",\"host\":\"db.example.com\"";
        for (String bad : new String[]{"{\"type\":\"module\",\"kind\":\"gone\",\"host\":\"db.example.com\"}",
                base + ",\"database\":\"d?allowLocalInfile=true\"}", base + ",\"ssl_mode\":\"off\"}"}) {
            EntityExchangeResult<String> r = createWarehouse(bad);
            assertThat(r.getStatus().value()).as(bad + " " + r.getResponseBody()).isEqualTo(400);
        }
        EntityExchangeResult<String> created = createWarehouse(base + ",\"database\":\"sales\"}");
        assertThat(created.getStatus().value()).as(created.getResponseBody()).isEqualTo(201);
        assertThat(body(created).get("options").get("kind").asString()).isEqualTo(SampleDatabaseKind.ID);
        assertThat(body(created).get("options").get("port").asInt()).isEqualTo(3307);
        String uri = "/datawarehouses/" + body(created).get("id").asString();
        assertThat(body(get(uri)).get("options").get("type").asString()).isEqualTo("module");
        EntityExchangeResult<String> changed = call(HttpMethod.PATCH, uri, alice(), "application/json-patch+json",
                "[{\"op\":\"replace\",\"path\":\"/options/kind\",\"value\":\"" + OTHER + "\"}]");
        assertThat(changed.getStatus().value()).as(changed.getResponseBody()).isEqualTo(400);
    }
}
