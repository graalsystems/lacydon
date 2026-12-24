package graal.systems.app.context;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The audit log is append-only: its rows outlive their organization. One created later under the same id must not
 * read them.
 */
class AuditOfADeletedTenantContextTest extends FullContextTest {

    private final String run = UUID.randomUUID().toString().substring(0, 8);

    @Test
    @DisplayName("rows written before the organization was created are neither listed nor exported")
    void rowsOfTheFormerOrganization() {
        String tenant = "au-" + this.run;
        String realm = "au-realm-" + this.run;
        organization(tenant, realm, "timestamp '2026-03-01 00:00:00'");
        row(tenant, "former", "2026-02-01 00:00:00");
        row(tenant, "current", "2026-04-01 00:00:00");

        for (String uri : new String[]{"/api/v1/audit/actions", "/api/v1/audit/actions/export"}) {
            assertThat(read(tenant, realm, uri)).as(uri).contains("current-" + this.run).doesNotContain("former-" + this.run);
        }
        assertThat(FullContext.queryString("select count(*) from s_iam.audit_action where id = 'former-" + this.run + "'")).isEqualTo("1");

    }

    @Test
    @DisplayName("the same for the logs of the assistants: the calls of the agents, who was seen today, the calls to the models")
    void logsOfTheAssistants() {
        String tenant = "as-" + this.run;
        String realm = "as-realm-" + this.run;
        organization(tenant, realm, "now() - interval '2 hours'");
        for (String[] row : new String[][]{{"former", "3 hours"}, {"current", "1 hour"}}) {
            String id = row[0] + "-" + this.run;
            FullContext.sql("insert into s_ai.agent_activity(id, tenant_id, created, principal_id, method, path, outcome, status) values ('"
                            + id + "', '" + tenant + "', now() - interval '" + row[1] + "', 'agent-" + id + "', 'GET', '/x', 'allowed', 200)",
                    "insert into s_ai.llm_usage(id, tenant_id, project_id, key_id, principal_type, principal_id, model, operation, "
                            + "prompt_tokens, completion_tokens, latency_ms, status, pii_masked, created) values ('" + id + "', '" + tenant
                            + "', 'p', 'k', 'client', 'agent-" + id + "', 'm', 'chat', 1, 1, 1, 200, 0, now() - interval '" + row[1] + "')");
        }

        String since = "since=2026-01-01T00:00:00Z";
        for (String uri : new String[]{"/api/v1/agent-activity", "/api/v1/agent-activity?" + since, "/api/v1/agents",
                "/api/v1/llm/usages", "/api/v1/llm/usages?" + since}) {
            assertThat(read(tenant, realm, uri)).as(uri).contains("agent-current-" + this.run).doesNotContain("former-" + this.run);
        }
    }

    /** An organization created at {@code created} (SQL), and its administrator. */
    private void organization(String tenant, String realm, String created) {
        FullContext.sql("insert into s_tenant.tenant(id, type, name, realm, sku, email, description, metadata, created, updated) values ('"
                        + tenant + "', 'standard', 'Audit', '" + realm + "', 'free', 'au@graal.test', 'Au', '{}', " + created + ", " + created + ")",
                "insert into s_iam.\"user\"(id, tenant_id, remote_user_id, username, password, email, locked, created, updated) values ('u-"
                        + tenant + "', '" + tenant + "', 'sub-" + tenant + "', 'u-" + tenant + "', '***************', '" + tenant
                        + "@graal.test', false, now(), now())",
                "insert into s_iam.role_assignment(id, tenant_id, role_id, principal_id, principal_type, resource_id, resource_type, "
                        + "created, updated) values ('ra-" + tenant + "', '" + tenant + "', '0000-0000-0000-0001', 'u-" + tenant
                        + "', 'user', '" + tenant + "', 'tenant', now(), now())");
    }

    private String read(String tenant, String realm, String uri) {
        return this.client.get().uri(uri).accept(MediaType.ALL)
                .header("X-Tenant", tenant).header("Authorization", "Bearer " + FullContext.userToken(realm, "sub-" + tenant))
                .exchange().expectStatus().isOk().expectBody(String.class).returnResult().getResponseBody();
    }

    private void row(String tenant, String name, String created) {
        FullContext.sql("insert into s_iam.audit_action(id, tenant_id, created, principal_type, principal_id, action, method, path, result) "
                + "values ('" + name + "-" + this.run + "', '" + tenant + "', timestamp '" + created + "', 'USER', 'someone', 'job.create', "
                + "'POST', '/api/v1/" + name + "-" + this.run + "', 'success')");
    }
}
