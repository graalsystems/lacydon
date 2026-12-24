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
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.EntityExchangeResult;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code POST /assignments} only assigns a role on a resource that exists in the tenant (2026-10-06,
 * the two {@code TODO} of {@code RoleAssignmentHandler}). Before: a Tenant Administrator set an
 * assignment on an invented project, on another tenant or on a type RBAC never reads — 201,
 * a dead row (or a permission set in advance on a future identifier). The role, for its part, was already checked
 * (visible from the tenant). All this AFTER the permission to share: without it, 403, whatever the resource.
 */
class AssignmentTargetExistsContextTest extends FullContextTest {

    static final MediaType ASSIGNMENT = MediaType.parseMediaType("application/vnd.graal.systems.v1.assignment+json");
    static final Pattern ID = Pattern.compile("\"id\"\\s*:\\s*\"([^\"]+)\"");
    static final String PROJECT_READER = "0000-0000-0000-0007";

    private final List<String> created = new ArrayList<>();

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
    }

    @AfterEach
    void clean() {
        for (String id : this.created) {
            FullContext.sql("delete from s_iam.role_assignment where id = '" + id.replace("'", "''") + "'");
        }
    }

    private EntityExchangeResult<String> post(String subject, String roleId, String resourceType, String resourceId) {
        String body = "{\"role_id\":\"" + roleId + "\",\"principal_type\":\"user\",\"principal_id\":\"c7-user-c\""
                + (resourceType == null ? "" : ",\"resource_type\":\"" + resourceType + "\"")
                + (resourceId == null ? "" : ",\"resource_id\":\"" + resourceId + "\"") + "}";
        EntityExchangeResult<String> r = this.client.post().uri("/api/v1/assignments")
                .contentType(ASSIGNMENT).accept(ASSIGNMENT)
                .header("X-Tenant", FullContext.TENANT_A).header("Authorization", "Bearer " + FullContext.userToken(FullContext.REALM_A, subject))
                .bodyValue(body).exchange().expectBody(String.class).returnResult();
        if (r.getStatus().is2xxSuccessful() && r.getResponseBody() != null) {
            Matcher id = ID.matcher(r.getResponseBody());
            if (id.find()) {
                this.created.add(id.group(1));
            }
        }
        return r;
    }

    private static void assertRefused(EntityExchangeResult<String> r, int status, String code) {
        assertThat(r.getStatus().value()).as(r.getResponseBody()).isEqualTo(status);
        assertThat(r.getResponseBody()).contains("\"" + code + "\"");
    }

    @Test
    @DisplayName("an existing resource of the tenant: 201 (project, identity, the tenant itself)")
    void anExistingResourceIsAssigned() {
        for (String[] target : new String[][]{{"project", "c7-project-a"}, {"identity", FullContext.IDENTITY_A}, {"tenant", FullContext.TENANT_A}}) {
            EntityExchangeResult<String> r = post("sub-a", PROJECT_READER, target[0], target[1]);
            assertThat(r.getStatus().value()).as(target[0] + ": " + r.getResponseBody()).isEqualTo(201);
        }
    }

    @Test
    @DisplayName("a missing resource, or one of another tenant: 400 RESOURCE_NOT_FOUND, nothing written")
    void aMissingResourceIsRefused() {
        String ghost = "project-fantome-" + UUID.randomUUID();
        assertRefused(post("sub-a", PROJECT_READER, "project", ghost), 400, "RESOURCE_NOT_FOUND");
        assertRefused(post("sub-a", PROJECT_READER, "project", "c7-project-b"), 400, "RESOURCE_NOT_FOUND");
        assertRefused(post("sub-a", PROJECT_READER, "tenant", FullContext.TENANT_B), 400, "RESOURCE_NOT_FOUND");
        assertThat(FullContext.queryString("select count(*)::text from s_iam.role_assignment where resource_id = '" + ghost + "'")).isEqualTo("0");
    }

    @Test
    @DisplayName("a type that RBAC never evaluates: 400 WRONG_TYPE_PARAMETER; a missing field: 400 MISSING_PARAMETER; an unknown role: 400 ROLE_NOT_FOUND")
    void typeFieldsAndRole() {
        assertRefused(post("sub-a", PROJECT_READER, "nimporte", "c7-project-a"), 400, "WRONG_TYPE_PARAMETER");
        assertRefused(post("sub-a", PROJECT_READER, "project", null), 400, "MISSING_PARAMETER");
        assertRefused(post("sub-a", PROJECT_READER, null, "c7-project-a"), 400, "MISSING_PARAMETER");
        assertRefused(post("sub-a", "0000-0000-0000-zzzz", "project", "c7-project-a"), 400, "ROLE_NOT_FOUND");
    }

    @Test
    @DisplayName("without the permission to share: 403, whether the resource exists or not (no existence oracle)")
    void rightBeforeExistence() {
        assertThat(post("sub-c", PROJECT_READER, "project", "c7-project-a").getStatus().value()).isEqualTo(403);
        assertThat(post("sub-c", PROJECT_READER, "project", "project-fantome-" + UUID.randomUUID()).getStatus().value()).isEqualTo(403);
    }
}
