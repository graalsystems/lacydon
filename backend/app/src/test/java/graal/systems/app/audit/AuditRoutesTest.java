package graal.systems.app.audit;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.iam.AuditActionCursor;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.util.LinkedMultiValueMap;


import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * What the audit log deduces from a path, against the REAL contract ({@code merged.yaml}).
 */
class AuditRoutesTest {

    private static AuditRoutes routes;

    @BeforeAll
    static void load() {
        routes = AuditRoutes.fromContract();
    }

    private static AuditRoutes.Route resolve(String method, String path) {
        return routes.resolve(HttpMethod.valueOf(method), path, new LinkedMultiValueMap<>());
    }

    @Test
    @DisplayName("create_job of the MCP: POST /projects/{projectId}/jobs -> /job/create, on the project")
    void createJob() {
        AuditRoutes.Route route = resolve("POST", "/api/v1/projects/p-1/jobs");
        assertThat(route.operationId()).isEqualTo("createJobForProject");
        assertThat(route.action()).isEqualTo("/job/create");
        assertThat(route.resourceType()).isEqualTo("job");
        assertThat(route.resourceId()).isNull();
        assertThat(route.projectId()).isEqualTo("p-1");
    }

    @Test
    @DisplayName("run_job and schedule_job: /run/create and /job/edit, with the job id")
    void runAndScheduleJob() {
        AuditRoutes.Route run = resolve("POST", "/api/v1/jobs/j-1/runs");
        assertThat(run.operationId()).isEqualTo("createRunForJob");
        assertThat(run.action()).isEqualTo("/run/create");

        AuditRoutes.Route schedule = resolve("PATCH", "/api/v1/jobs/j-1");
        assertThat(schedule.operationId()).isEqualTo("updateJob");
        assertThat(schedule.action()).isEqualTo("/job/edit");
        assertThat(schedule.resourceId()).isEqualTo("j-1");
    }

    @Test
    @DisplayName("an action on an item: POST /identities/{id}/secret -> /identity/secret")
    void aGestureOnAnItem() {
        AuditRoutes.Route route = resolve("POST", "/api/v1/identities/i-1/secret");
        assertThat(route.operationId()).isEqualTo("rotateIdentitySecret");
        assertThat(route.action()).isEqualTo("/identity/secret");
        assertThat(route.resourceType()).isEqualTo("identity");
        assertThat(route.resourceId()).isEqualTo("i-1");
    }

    @Test
    @DisplayName("deletion of a project: /project/delete, the project is the resource")
    void deleteProject() {
        AuditRoutes.Route route = resolve("DELETE", "/api/v1/projects/p-9");
        assertThat(route.action()).isEqualTo("/project/delete");
        assertThat(route.projectId()).isEqualTo("p-9");
    }

    @Test
    @DisplayName("outside the contract: deduced from the first segment, without an operation")
    void outsideTheContract() {
        AuditRoutes.Route route = resolve("POST", "/api/v1/null-part");
        assertThat(route.operationId()).isNull();
        assertThat(route.action()).isEqualTo("/null-part/create");
    }

    @Test
    @DisplayName("singulier: identities -> identity, jobs -> job")
    void singular() {
        assertThat(AuditRoutes.singular("identities")).isEqualTo("identity");
        assertThat(AuditRoutes.singular("jobs")).isEqualTo("job");
        assertThat(AuditRoutes.singular("instance-types")).isEqualTo("instance-type");
    }

    @Test
    @DisplayName("cursor: exact round trip to the nanosecond, and a forged cursor is refused")
    void cursorRoundTrip() {
        AuditActionCursor cursor = new AuditActionCursor("2026-09-30T10:00:00.123456", "0b6a4c1e-8f2d-4d6e-9a51-3c2b1a0f9e8d");
        assertThat(AuditActionCursor.decode(cursor.encode())).isEqualTo(cursor);
        assertThatThrownBy(() -> AuditActionCursor.decode("not-a-cursor")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AuditActionCursor.decode("")).isInstanceOf(IllegalArgumentException.class);
        // A well-encoded cursor whose date is not one: rejected before the database.
        String forged = java.util.Base64.getUrlEncoder().withoutPadding()
                .encodeToString("v1|1' or '1'='1|abc".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        assertThatThrownBy(() -> AuditActionCursor.decode(forged)).isInstanceOf(IllegalArgumentException.class);
    }
}
