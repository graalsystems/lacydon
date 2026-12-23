package graal.systems.app.context;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Metadata;
import graal.systems.core.SystemAuthentications;
import graal.systems.core.Tenant;
import graal.systems.system.Event;
import graal.systems.system.port.EventManagerInputPort;
import graal.systems.system.port.TenantManagerInputPort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.EntityExchangeResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The per-step preview (F2.4, lot L07) in the real context: the refusals BEFORE any run (without permission,
 * unknown job, non low-code job, unknown step, limit out of bounds) and the end of a preview run —
 * the {@code GRAAL_PREVIEW} line reread by the scheduler becomes the preview result. The
 * real launch of a preview run requires a cluster: it is proven on k3d (gap registry).
 */
class LowCodePreviewContextTest extends FullContextTest {

    static final String TENANT_A = FullContext.TENANT_A;
    private final ObjectMapper json = new ObjectMapper();
    private String project;
    private String lowcodeJob;
    private String bashJob;

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
        String s = UUID.randomUUID().toString().substring(0, 8);
        this.project = "c7l7-pv-project-" + s;
        this.lowcodeJob = "c7l7-pv-lowcode-" + s;
        this.bashJob = "c7l7-pv-bash-" + s;
        String definition = "{\"type\":\"lowcode\",\"mode\":\"pandas\",\"definition\":{\"id\":\"d\",\"tasks\":["
                + "{\"id\":\"read\",\"type\":\"read\",\"params\":{}},"
                + "{\"id\":\"filter\",\"type\":\"filter\",\"dependency\":[\"read\"],\"params\":{}}]}}";
        FullContext.sql(
                "insert into s_system.project(id, tenant_id, name, description, scope, created, updated, locked, favorite, badge, owner) values "
                        + "('" + this.project + "', '" + TENANT_A + "', 'Preview project', 'l07', 'user', now(), now(), false, false, '#0a0a0a', 'c7-user-a')",
                job(this.lowcodeJob, definition),
                job(this.bashJob, "{\"type\":\"bash\"}"));
    }

    private String job(String id, String options) {
        return "insert into s_system.job(id, identity_id, scope, tenant_id, project_id, created, description, max_retries, metadata, labels, "
                + "name, notifications, libraries, secrets, options, parameters, schedule, timeout_seconds, updated, owner, is_continuous) values "
                + "('" + id + "', '" + FullContext.IDENTITY_A + "', 'user', '" + TENANT_A + "', '" + this.project + "', now(), 'preview', 0, '{}', '{}', "
                + "'" + id + "', '{}', '[]', '[]', '" + options.replace("'", "''") + "', '[]', null, 0, now(), 'c7-user-a', false)";
    }

    private EntityExchangeResult<String> call(HttpMethod method, String uri, String token, String body) {
        var spec = this.client.method(method).uri("/api/v1" + uri)
                .header("Authorization", "Bearer " + token).header("X-Tenant", TENANT_A).accept(MediaType.ALL);
        return (body == null ? spec : spec.contentType(MediaType.APPLICATION_JSON).bodyValue(body))
                .exchange().expectBody(String.class).returnResult();
    }

    private JsonNode body(EntityExchangeResult<String> r) {
        return this.json.readTree(r.getResponseBody() == null ? "null" : r.getResponseBody());
    }

    private static String alice() {
        return FullContext.userToken(FullContext.REALM_A, "sub-a");
    }

    private static String carole() {
        return FullContext.userToken(FullContext.REALM_A, "sub-c");
    }

    @Test
    @DisplayName("refusal before any run: without the permission 403 (body not read), unknown job 404, non low-code job, unknown step, limit out of bounds 400")
    void refusals() {
        String base = "/jobs/" + this.lowcodeJob + "/previews";
        assertThat(call(HttpMethod.POST, base, carole(), "{\"task\":42}").getStatus().value()).isIn(403, 404);
        assertThat(call(HttpMethod.POST, "/jobs/unknown/previews", alice(), "{\"task\":\"filter\"}").getStatus().value()).isEqualTo(404);
        EntityExchangeResult<String> bash = call(HttpMethod.POST, "/jobs/" + this.bashJob + "/previews", alice(), "{\"task\":\"x\",\"infrastructure_id\":\"i\"}");
        assertThat(bash.getStatus().value()).isEqualTo(400);
        assertThat(body(bash).get("code").asString()).isEqualTo("PREVIEW_INVALID");
        EntityExchangeResult<String> unknown = call(HttpMethod.POST, base, alice(), "{\"task\":\"absent\",\"infrastructure_id\":\"i\"}");
        assertThat(unknown.getStatus().value()).isEqualTo(400);
        assertThat(body(unknown).get("code").asString()).isEqualTo("PREVIEW_INVALID");
        EntityExchangeResult<String> limit = call(HttpMethod.POST, base, alice(), "{\"task\":\"filter\",\"limit\":100000,\"infrastructure_id\":\"i\"}");
        assertThat(limit.getStatus().value()).isEqualTo(400);
        EntityExchangeResult<String> noInfra = call(HttpMethod.POST, base, alice(), "{\"task\":\"filter\"}");
        assertThat(noInfra.getStatus().value()).as("no past run, no infrastructure: explicit 400").isEqualTo(400);
        assertThat(body(noInfra).get("code").asString()).isEqualTo("MISSING_PARAMETER");
        assertThat(call(HttpMethod.GET, base + "/unknown", alice(), null).getStatus().value()).isEqualTo(404);
    }

    @Test
    @DisplayName("end of a preview run: the GRAAL_PREVIEW line becomes the result; without a line, the preview fails and says so")
    void aFinishedPreviewRunFillsThePreview() {
        String preview = "c7l7-pv-" + UUID.randomUUID();
        String run = "c7l7-pv-run-" + UUID.randomUUID();
        FullContext.sql(
                "insert into s_system.lowcode_preview(id, tenant_id, project_id, job_id, run_id, task_id, status, created, updated) values "
                        + "('" + preview + "', '" + TENANT_A + "', '" + this.project + "', '" + this.lowcodeJob + "', '" + run + "', 'filter', 'running', now(), now())",
                "insert into s_system.run(id, tenant_id, project_id, job_id, infrastructure_id, device_id, created, description, "
                        + "is_continuous, metadata, name, owner, status, parameters, updated) values "
                        + "('" + run + "', '" + TENANT_A + "', '" + this.project + "', '" + this.lowcodeJob + "', null, null, now(), 'preview', false, "
                        + "'{\"lowcode_preview\":\"" + preview + "\"}', 'Filter preview', 'c7-user-a', 'running', '[]', now())");
        finish(run, Map.of("preview", Map.of("version", 1, "task_id", "filter",
                "columns", List.of(Map.of("name", "region", "type", "str"), Map.of("name", "total", "type", "float64")),
                "rows", List.of(List.of("Bretagne", 12.5), List.of("Normandie", 7.0)), "truncated", false)));
        EntityExchangeResult<String> done = call(HttpMethod.GET, "/jobs/" + this.lowcodeJob + "/previews/" + preview, alice(), null);
        assertThat(done.getStatus().value()).as(done.getResponseBody()).isEqualTo(200);
        assertThat(body(done).get("status").asString()).isEqualTo("complete");
        assertThat(body(done).get("result").get("rows").get(0).get(0).asString()).isEqualTo("Bretagne");
        assertThat(body(done).get("run_id").asString()).isEqualTo(run);
        assertThat(call(HttpMethod.GET, "/jobs/" + this.lowcodeJob + "/previews/" + preview, carole(), null).getStatus().value()).isIn(403, 404);

        String preview2 = "c7l7-pv-" + UUID.randomUUID();
        String run2 = "c7l7-pv-run-" + UUID.randomUUID();
        FullContext.sql(
                "insert into s_system.lowcode_preview(id, tenant_id, project_id, job_id, run_id, task_id, status, created, updated) values "
                        + "('" + preview2 + "', '" + TENANT_A + "', '" + this.project + "', '" + this.lowcodeJob + "', '" + run2 + "', 'filter', 'running', now(), now())",
                "insert into s_system.run(id, tenant_id, project_id, job_id, infrastructure_id, device_id, created, description, "
                        + "is_continuous, metadata, name, owner, status, parameters, updated) values "
                        + "('" + run2 + "', '" + TENANT_A + "', '" + this.project + "', '" + this.lowcodeJob + "', null, null, now(), 'preview', false, "
                        + "'{\"lowcode_preview\":\"" + preview2 + "\"}', 'Filter preview', 'c7-user-a', 'running', '[]', now())");
        finish(run2, null);
        JsonNode failed = body(call(HttpMethod.GET, "/jobs/" + this.lowcodeJob + "/previews/" + preview2, alice(), null));
        assertThat(failed.get("status").asString()).isEqualTo("failed");
        assertThat(failed.get("error").asString()).contains("without printing a preview");
    }

    private void finish(String run, Map<String, Object> artifacts) {
        Event event = new Event();
        event.setTenantId(TENANT_A);
        event.setObjectType("run");
        event.setObjectId(run);
        event.setType("complete");
        event.setMessage("Done!");
        event.setAt(Instant.now());
        Metadata metadata = new Metadata();
        metadata.set("project_id", this.project);
        metadata.set("job_id", this.lowcodeJob);
        metadata.set("status", "complete");
        if (artifacts != null) {
            metadata.set("artifacts", artifacts);
        }
        event.setMetadata(metadata);
        Tenant tenant = this.context.getBean(TenantManagerInputPort.class).findTenantById(TENANT_A).block(Duration.ofSeconds(30));
        SystemAuthentications.runAsSystem(this.context.getBean(EventManagerInputPort.class).createEventForObjectTypeAndId(tenant, event),
                TENANT_A, FullContext.ISSUER_ORIGIN).block(Duration.ofSeconds(60));
    }
}
