package graal.systems.app.context;

/*-
 * #%L
 * Graal Platform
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

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The maintenance routes of a table in the REAL context (ADR 0135): they exist, check the permission before the body,
 * refuse a table without engine, answer 501 where no engine can write to the lake (this harness), and the POST leaves
 * its audit row.
 */
class TableMaintenanceContextTest extends FullContextTest {

    static final String TENANT_A = FullContext.TENANT_A;

    private final ObjectMapper json = new ObjectMapper();
    private String layer;
    private String database;
    private String table;

    private static String alice() {
        return FullContext.userToken(FullContext.REALM_A, "sub-a");
    }

    private static String carole() {
        return FullContext.userToken(FullContext.REALM_A, "sub-c");
    }

    private EntityExchangeResult<String> call(HttpMethod method, String uri, String token, String contentType, String body) {
        var spec = this.client.method(method).uri("/api/v1" + uri)
                .header("Authorization", "Bearer " + token).header("X-Tenant", TENANT_A).accept(MediaType.ALL);
        if (body != null) {
            return spec.contentType(MediaType.parseMediaType(contentType)).bodyValue(body).exchange().expectBody(String.class).returnResult();
        }
        return spec.exchange().expectBody(String.class).returnResult();
    }

    private String create(String uri, String contentType, String body) {
        EntityExchangeResult<String> r = call(HttpMethod.POST, uri, alice(), contentType, body);
        assertThat(r.getStatus().value()).as(uri + " " + r.getResponseBody()).isEqualTo(201);
        return this.json.readTree(r.getResponseBody()).get("id").asString();
    }

    private String code(EntityExchangeResult<String> r) {
        JsonNode body = this.json.readTree(r.getResponseBody() == null ? "{}" : r.getResponseBody());
        return body.path("code").asString("");
    }

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        this.layer = create("/layers", "application/vnd.graal.systems.v1.layer+json",
                "{\"name\":\"tm-" + suffix + "\",\"technical_name\":\"tm-" + suffix + "\",\"description\":\"tm\"}");
        this.database = create("/layers/" + this.layer + "/databases", "application/vnd.graal.systems.v1.database+json",
                "{\"name\":\"tm\",\"technical_name\":\"tm\"}");
        this.table = create("/layers/" + this.layer + "/databases/" + this.database + "/tables", "application/vnd.graal.systems.v1.table+json",
                "{\"name\":\"events\",\"technical_name\":\"events\",\"type\":\"dataset\",\"uri\":\"s3://b/events\",\"format\":\"iceberg\"}");
    }

    @AfterEach
    void clean() {
        FullContext.sql("delete from s_meta.layer where technical_name like 'tm-%'");
    }

    private String maintenance() {
        return "/layers/" + this.layer + "/databases/" + this.database + "/tables/" + this.table + "/maintenance";
    }

    @Test
    @DisplayName("without the permission: 403 on read, request and cancellation, whatever the body says")
    void permissionFirst() {
        for (String body : new String[]{"{\"operations\":[\"optimize\"]}", "{\"operations\":[\"expire_snapshots\"],\"retention_days\":1}",
                "{\"operations\":[\"vacuum\"]}", "not json", "{}"}) {
            assertThat(call(HttpMethod.POST, maintenance(), carole(), "application/json", body).getStatus().value())
                    .as(body).isEqualTo(403);
        }
        assertThat(call(HttpMethod.GET, maintenance(), carole(), null, null).getStatus().value()).isEqualTo(403);
        assertThat(call(HttpMethod.DELETE, maintenance() + "/x", carole(), null, null).getStatus().value()).isEqualTo(403);
    }

    @Test
    @DisplayName("a table without engine reference: 400; with one but no lake for dedicated engines: 501; the POST is audited")
    void noEngineThenNoLake() {
        EntityExchangeResult<String> none = call(HttpMethod.POST, maintenance(), alice(), "application/json", "{\"operations\":[\"optimize\"]}");
        assertThat(none.getStatus().value()).as(none.getResponseBody()).isEqualTo(400);
        assertThat(code(none)).isEqualTo("TABLE_WITHOUT_ENGINE");

        FullContext.sql("update s_meta.\"table\" set engine_catalog = 'iceberg', engine_namespace = 't_" + TENANT_A.replace('-', '_')
                + "', engine_name = 'events' where id = '" + this.table + "'");
        for (EntityExchangeResult<String> r : java.util.List.of(
                call(HttpMethod.POST, maintenance(), alice(), "application/json", "{\"operations\":[\"optimize\"]}"),
                call(HttpMethod.GET, maintenance(), alice(), null, null),
                call(HttpMethod.DELETE, maintenance() + "/x", alice(), null, null))) {
            assertThat(r.getStatus().value()).as(r.getResponseBody()).isEqualTo(501);
            assertThat(r.getResponseBody()).contains("feature_disabled");
        }

        assertThat(FullContext.queryString("select count(*)::text from s_iam.audit_action where tenant_id = '" + TENANT_A
                + "' and method = 'POST' and path like '%/tables/" + this.table + "/maintenance' and operation_id = 'requestTableMaintenance'"))
                .isEqualTo("2");
    }
}
