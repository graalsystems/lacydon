// SPDX-License-Identifier: Apache-2.0
package graal.systems.app.rbac;

import graal.systems.app.context.FullContext;
import graal.systems.app.context.FullContextTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.EntityExchangeResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The alerts of a job (workstream P2 "product alerts", 2026-10-19) in the REAL context, through
 * the REAL security chain: a JSON PATCH that adds a webhook returns its {@code id} and its secret
 * ONCE (sealed in the database, absent from the job JSON), a reread no longer returns it, a second PATCH
 * keeps it; type {@code ai} answers 501 {@code feature_disabled}; the send history is read with the
 * permission to read the job, not without.
 */
class JobAlertsContextTest extends FullContextTest {

    private static final MediaType PATCH = MediaType.parseMediaType("application/json-patch+json");
    private final ObjectMapper json = new ObjectMapper();

    @BeforeEach
    void seed() throws Exception {
        FullContext.seedTwoTenants();
        RealResources.reseed();
    }

    @AfterEach
    void clean() {
        FullContext.sql("delete from s_system.notification_secret where tenant_id = '" + FullContext.TENANT_A + "'",
                "delete from s_system.notification_delivery where tenant_id = '" + FullContext.TENANT_A + "'");
    }

    private String alice() {
        return "Bearer " + FullContext.userToken(FullContext.REALM_A, "sub-a");
    }

    private String carole() {
        return "Bearer " + FullContext.userToken(FullContext.REALM_A, "sub-c");
    }

    private EntityExchangeResult<String> patch(String body) {
        return this.client.patch().uri("/api/v1/jobs/bal-job")
                .header(HttpHeaders.AUTHORIZATION, alice()).header("X-Tenant", FullContext.TENANT_A)
                .contentType(PATCH).accept(MediaType.ALL).bodyValue(body)
                .exchange().expectBody(String.class).returnResult();
    }

    private EntityExchangeResult<String> get(String uri, String authorization) {
        return this.client.get().uri(uri)
                .header(HttpHeaders.AUTHORIZATION, authorization).header("X-Tenant", FullContext.TENANT_A)
                .accept(MediaType.ALL)
                .exchange().expectBody(String.class).returnResult();
    }

    private static final String OPTIONS = "{\"op\":\"add\",\"path\":\"/options\",\"value\":{\"type\":\"python\",\"instance_type\":\"Standard_Development_D1_v1\"}}";

    @Test
    @DisplayName("PATCH of a webhook: id and secret returned once, sealed, never read back; second PATCH: same id, no secret; ai: 501")
    void secretOnce() throws Exception {
        EntityExchangeResult<String> first = patch("[" + OPTIONS + ",{\"op\":\"add\",\"path\":\"/notifications\",\"value\":{\"on_failure\":["
                + "{\"type\":\"webhook\",\"url\":\"https://hooks.example.test/alert\",\"method\":\"POST\",\"include_log_tail\":true,"
                + "\"secret\":\"sent-by-the-client\"},{\"type\":\"mail\",\"to\":\"ops@example.test\"}]}}]");
        assertThat(first.getStatus().value()).as(first.getResponseBody()).isEqualTo(200);
        JsonNode hook = this.json.readTree(first.getResponseBody()).get("notifications").get("on_failure").get(0);
        String id = hook.get("id").asString();
        String secret = hook.get("secret").asString();
        assertThat(secret).hasSize(64).isNotEqualTo("sent-by-the-client");
        assertThat(hook.get("include_log_tail").asBoolean()).isTrue();
        assertThat(FullContext.queryString("select secret from s_system.notification_secret where id = '" + id + "'"))
                .as("sealed in the database").startsWith("enc:").doesNotContain(secret);
        assertThat(FullContext.queryString("select notifications from s_system.job where id = 'bal-job'"))
                .contains(id).doesNotContain(secret).doesNotContain("sent-by-the-client");

        EntityExchangeResult<String> read = get("/api/v1/jobs/bal-job", alice());
        assertThat(read.getStatus().value()).isEqualTo(200);
        JsonNode reread = this.json.readTree(read.getResponseBody()).get("notifications").get("on_failure").get(0);
        assertThat(reread.get("id").asString()).isEqualTo(id);
        assertThat(reread.has("secret")).as("never read back").isFalse();

        EntityExchangeResult<String> second = patch("[{\"op\":\"replace\",\"path\":\"/description\",\"value\":\"alerts\"}]");
        assertThat(second.getStatus().value()).as(second.getResponseBody()).isEqualTo(200);
        JsonNode kept = this.json.readTree(second.getResponseBody()).get("notifications").get("on_failure").get(0);
        assertThat(kept.get("id").asString()).isEqualTo(id);
        assertThat(kept.has("secret")).isFalse();

        EntityExchangeResult<String> ai = patch("[{\"op\":\"add\",\"path\":\"/notifications/on_failure/-\",\"value\":{\"type\":\"ai\",\"key\":\"key-dummy\"}}]");
        assertThat(ai.getStatus().value()).as(ai.getResponseBody()).isEqualTo(501);
        assertThat(ai.getResponseBody()).contains("feature_disabled");
        assertThat(FullContext.queryString("select notifications from s_system.job where id = 'bal-job'")).doesNotContain("key-dummy");
    }

    @Test
    @DisplayName("delivery history: read with the permission to read the job (most recent first, snake_case); refused without an assignment")
    void deliveries() throws Exception {
        EntityExchangeResult<String> empty = get("/api/v1/jobs/bal-job/notification-deliveries", alice());
        assertThat(empty.getStatus().value()).as(empty.getResponseBody()).isEqualTo(200);
        assertThat(this.json.readTree(empty.getResponseBody())).isEmpty();

        FullContext.sql("insert into s_system.notification_delivery (id, tenant_id, source_kind, source_id, run_id, notification_id, type,"
                        + " event, outcome, attempts, status_code, destination, duration_ms, created) values"
                        + " ('d-1', '" + FullContext.TENANT_A + "', 'job', 'bal-job', 'bal-run', 'n-1', 'webhook', 'run.failed', 'failed', 4, 503,"
                        + " 'https://hooks.example.test/alert', 1200, now() - interval '1 minute'),"
                        + " ('d-2', '" + FullContext.TENANT_A + "', 'job', 'bal-job', 'bal-run', null, 'mail', 'run.failed', 'delivered', 1, null,"
                        + " null, 30, now())");
        EntityExchangeResult<String> found = get("/api/v1/jobs/bal-job/notification-deliveries", alice());
        assertThat(found.getStatus().value()).isEqualTo(200);
        JsonNode list = this.json.readTree(found.getResponseBody());
        assertThat(list).hasSize(2);
        assertThat(list.get(0).get("id").asString()).isEqualTo("d-2");
        assertThat(list.get(1).get("status_code").asInt()).isEqualTo(503);
        assertThat(list.get(1).get("attempts").asInt()).isEqualTo(4);
        assertThat(list.get(1).get("run_id").asString()).isEqualTo("bal-run");
        assertThat(list.get(1).get("source_kind").asString()).isEqualTo("job");

        int refused = get("/api/v1/jobs/bal-job/notification-deliveries", carole()).getStatus().value();
        assertThat(refused).as("without an assignment").isIn(403, 404);
    }
}
