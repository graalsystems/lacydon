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
 * {@code POST /assignments} n'affecte un rôle que sur une ressource qui existe dans le locataire (2026-10-06,
 * les deux {@code TODO} de {@code RoleAssignmentHandler}). Avant : un Tenant Administrator posait une
 * affectation sur un projet inventé, sur un autre locataire ou sur un type que le RBAC ne lit jamais — 201,
 * une ligne morte (ou un droit posé à l'avance sur un identifiant à venir). Le rôle, lui, était déjà vérifié
 * (visible du locataire). Tout cela APRÈS le droit de partager : sans lui, 403, quelle que soit la ressource.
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
    @DisplayName("une ressource existante du locataire : 201 (projet, identité, le locataire lui-même)")
    void anExistingResourceIsAssigned() {
        for (String[] target : new String[][]{{"project", "c7-projet-a"}, {"identity", FullContext.IDENTITY_A}, {"tenant", FullContext.TENANT_A}}) {
            EntityExchangeResult<String> r = post("sub-a", PROJECT_READER, target[0], target[1]);
            assertThat(r.getStatus().value()).as(target[0] + " : " + r.getResponseBody()).isEqualTo(201);
        }
    }

    @Test
    @DisplayName("une ressource absente, ou d'un autre locataire : 400 RESOURCE_NOT_FOUND, rien d'écrit")
    void aMissingResourceIsRefused() {
        String ghost = "projet-fantome-" + UUID.randomUUID();
        assertRefused(post("sub-a", PROJECT_READER, "project", ghost), 400, "RESOURCE_NOT_FOUND");
        assertRefused(post("sub-a", PROJECT_READER, "project", "c7-projet-b"), 400, "RESOURCE_NOT_FOUND");
        assertRefused(post("sub-a", PROJECT_READER, "tenant", FullContext.TENANT_B), 400, "RESOURCE_NOT_FOUND");
        assertThat(FullContext.queryString("select count(*)::text from s_iam.role_assignment where resource_id = '" + ghost + "'")).isEqualTo("0");
    }

    @Test
    @DisplayName("un type que le RBAC n'évalue jamais : 400 WRONG_TYPE_PARAMETER ; un champ absent : 400 MISSING_PARAMETER ; un rôle inconnu : 400 ROLE_NOT_FOUND")
    void typeFieldsAndRole() {
        assertRefused(post("sub-a", PROJECT_READER, "nimporte", "c7-projet-a"), 400, "WRONG_TYPE_PARAMETER");
        assertRefused(post("sub-a", PROJECT_READER, "project", null), 400, "MISSING_PARAMETER");
        assertRefused(post("sub-a", PROJECT_READER, null, "c7-projet-a"), 400, "MISSING_PARAMETER");
        assertRefused(post("sub-a", "0000-0000-0000-zzzz", "project", "c7-projet-a"), 400, "ROLE_NOT_FOUND");
    }

    @Test
    @DisplayName("sans droit de partager : 403, que la ressource existe ou non (aucun oracle d'existence)")
    void rightBeforeExistence() {
        assertThat(post("sub-c", PROJECT_READER, "project", "c7-projet-a").getStatus().value()).isEqualTo(403);
        assertThat(post("sub-c", PROJECT_READER, "project", "projet-fantome-" + UUID.randomUUID()).getStatus().value()).isEqualTo(403);
    }
}
