package graal.systems.app.context;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.EntityExchangeResult;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Debt 17 (2026-10-03): deleting a project or a job removes the assignments they carry
 * ({@code s_iam.role_assignment}). Before, they stayed in the database pointing to a vanished resource.
 */
class OrphanAssignmentsContextTest extends FullContextTest {

    static final String TENANT_A = FullContext.TENANT_A;
    static final MediaType PROJECT = MediaType.parseMediaType("application/vnd.graal.systems.v1.project+json");

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
    }

    private static String alice() {
        return FullContext.userToken(FullContext.REALM_A, "sub-a");
    }

    private static String count(String type, String id) {
        return FullContext.queryString("select count(*)::text from s_iam.role_assignment where resource_type = '" + type + "' and resource_id = '" + id + "'");
    }

    private static String job(String projectId) {
        String id = "c17-job-" + UUID.randomUUID();
        FullContext.sql("insert into s_system.job(id, identity_id, scope, tenant_id, project_id, created, description, max_retries, metadata, labels, "
                + "name, notifications, libraries, secrets, options, parameters, schedule, timeout_seconds, updated, owner, is_continuous) values "
                + "('" + id + "', '" + FullContext.IDENTITY_A + "', 'user', '" + TENANT_A + "', '" + projectId + "', now(), 'debt 17', 0, '{}', '{}', "
                + "'" + id + "', '{}', '[]', '[]', '{\"type\":\"bash\"}', '[]', null, 0, now(), 'c7-user-a', false)",
                "insert into s_iam.role_assignment(id, tenant_id, role_id, principal_id, principal_type, resource_id, resource_type, created, updated) values "
                        + "('" + UUID.randomUUID() + "', '" + TENANT_A + "', '0000-0000-0000-0010', 'c7-user-c', 'user', '" + id + "', 'job', now(), now())");
        return id;
    }

    private String createProject() {
        EntityExchangeResult<String> created = this.client.post().uri("/api/v1/projects")
                .header("X-Tenant", TENANT_A).header("Authorization", "Bearer " + alice())
                .contentType(PROJECT).accept(PROJECT)
                .bodyValue("{\"name\":\"debt-17-" + UUID.randomUUID() + "\"}")
                .exchange().expectBody(String.class).returnResult();
        assertThat(created.getStatus().value()).as(created.getResponseBody()).isEqualTo(201);
        String body = created.getResponseBody();
        int at = body.indexOf("\"id\":\"") + 6;
        return body.substring(at, body.indexOf('"', at));
    }

    private int delete(String uri) {
        return this.client.delete().uri(uri).header("X-Tenant", TENANT_A).header("Authorization", "Bearer " + alice())
                .exchange().expectBody(String.class).returnResult().getStatus().value();
    }

    @Test
    @DisplayName("DELETE /projects/{id}: no assignment left on the project or on its jobs")
    void deletingAProjectForgetsItsAssignments() {
        String project = createProject();
        String job = job(project);
        // One more assignment on the project, besides Project Owner set at creation.
        FullContext.sql("insert into s_iam.role_assignment(id, tenant_id, role_id, principal_id, principal_type, resource_id, resource_type, created, updated) values "
                + "('" + UUID.randomUUID() + "', '" + TENANT_A + "', '0000-0000-0000-0007', 'c7-user-c', 'user', '" + project + "', 'project', now(), now())");
        assertThat(Integer.parseInt(count("project", project))).as("before").isGreaterThanOrEqualTo(2);
        assertThat(count("job", job)).isEqualTo("1");

        assertThat(delete("/api/v1/projects/" + project)).isEqualTo(202);

        assertThat(count("project", project)).as("assignments of the deleted project").isEqualTo("0");
        assertThat(count("job", job)).as("assignments of their job").isEqualTo("0");
    }

    @Test
    @DisplayName("DELETE /jobs/{id}: no assignment left on the job; those of the project remain")
    void deletingAJobForgetsItsAssignments() {
        String project = createProject();
        String job = job(project);
        String projectBefore = count("project", project);

        assertThat(delete("/api/v1/jobs/" + job)).isEqualTo(202);

        assertThat(count("job", job)).as("assignments of the deleted job").isEqualTo("0");
        assertThat(count("project", project)).as("those of the project").isEqualTo(projectBefore);
    }
}
