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
import org.springframework.test.web.reactive.server.WebTestClient;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * L'appartenance à un groupe (dette 18, 2026-10-03), dans le vrai contexte et le vrai RBAC.
 *
 * <p>Être membre, c'est recevoir les affectations du groupe : écrire l'appartenance est donc un
 * octroi de droits. Le scénario est celui d'une escalade : carole (aucune affectation) ne lit pas
 * le projet, ne peut ni créer un groupe, ni s'ajouter à celui qui le lit ; alice (Tenant
 * Administrator) l'y ajoute, carole lit le projet ; retirée, elle ne le lit plus.</p>
 */
class GroupMembershipContextTest extends FullContextTest {

    static final String TENANT_A = FullContext.TENANT_A;
    static final String PROJECT_A = "c7-projet-a";
    static final MediaType GROUP = MediaType.parseMediaType("application/vnd.graal.systems.v1.group+json");
    static final MediaType USER = MediaType.parseMediaType("application/vnd.graal.systems.v1.user+json");
    static final MediaType ROLES = MediaType.parseMediaType("application/vnd.graal.systems.v1.roleassignment+json");
    static final MediaType PROJECT = MediaType.parseMediaType("application/vnd.graal.systems.v1.project+json");

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
    }

    private static String alice() {
        return FullContext.userToken(FullContext.REALM_A, "sub-a");
    }

    private static String carole() {
        return FullContext.userToken(FullContext.REALM_A, "sub-c");
    }

    private WebTestClient.RequestHeadersSpec<?> as(String token, WebTestClient.RequestHeadersSpec<?> spec) {
        return spec.header("Authorization", "Bearer " + token).header("X-Tenant", TENANT_A);
    }

    private int status(String token, WebTestClient.RequestHeadersSpec<?> spec) {
        return as(token, spec).exchange().expectBody(String.class).returnResult().getStatus().value();
    }

    private String createGroup(String token, String name) {
        EntityExchangeResult<String> created = as(token, this.client.post().uri("/api/v1/groups")
                .accept(GROUP).contentType(MediaType.APPLICATION_JSON).bodyValue("{\"name\":\"" + name + "\"}"))
                .exchange().expectBody(String.class).returnResult();
        assertThat(created.getStatus().value()).as("création : %s", created.getResponseBody()).isEqualTo(201);
        String body = created.getResponseBody();
        int at = body.indexOf("\"id\":\"") + 6;
        return body.substring(at, body.indexOf('"', at));
    }

    private int readProject(String token) {
        return status(token, this.client.get().uri("/api/v1/projects/" + PROJECT_A).accept(PROJECT));
    }

    @Test
    @DisplayName("créer et supprimer un groupe exige /group/create et /group/delete : 403 pour un utilisateur sans droit")
    void groupWritesAreGated() {
        assertThat(status(carole(), this.client.post().uri("/api/v1/groups").accept(GROUP)
                .contentType(MediaType.APPLICATION_JSON).bodyValue("{\"name\":\"carole-" + UUID.randomUUID() + "\"}")))
                .as("création par carole").isEqualTo(403);
        String group = createGroup(alice(), "alice-" + UUID.randomUUID());
        assertThat(status(carole(), this.client.delete().uri("/api/v1/groups/" + group))).as("suppression par carole").isEqualTo(403);
        assertThat(status(alice(), this.client.delete().uri("/api/v1/groups/" + group))).as("suppression par alice").isEqualTo(202);
    }

    @Test
    @DisplayName("un membre reçoit les affectations du groupe ; seul /group/grant écrit l'appartenance ; retiré, il les perd")
    void membershipGrantsTheGroupRoles() {
        String group = createGroup(alice(), "lecteurs-" + UUID.randomUUID());
        // Project Reader sur le projet A, affecté au GROUPE.
        FullContext.sql("insert into s_iam.role_assignment(id, tenant_id, role_id, principal_id, principal_type, resource_id, resource_type, created, updated) values "
                + "('" + UUID.randomUUID() + "', '" + TENANT_A + "', '0000-0000-0000-0007', '" + group + "', 'group', '" + PROJECT_A + "', 'project', now(), now())");
        String member = "/api/v1/groups/" + group + "/users/c7-user-c";

        assertThat(readProject(carole())).as("carole, avant").isEqualTo(403);
        assertThat(status(carole(), this.client.put().uri(member))).as("carole s'ajoute elle-même").isEqualTo(403);
        assertThat(status(carole(), this.client.get().uri("/api/v1/groups/" + group + "/users").accept(USER)))
                .as("carole liste les membres").isEqualTo(403);

        assertThat(status(alice(), this.client.put().uri(member))).as("alice ajoute carole").isEqualTo(204);
        assertThat(status(alice(), this.client.put().uri(member))).as("idempotent").isEqualTo(204);
        assertThat(readProject(carole())).as("carole, membre").isEqualTo(200);

        String members = as(alice(), this.client.get().uri("/api/v1/groups/" + group + "/users").accept(USER))
                .exchange().expectStatus().isOk().expectBody(String.class).returnResult().getResponseBody();
        assertThat(members).contains("c7-user-c").doesNotContain("c7-user-a");
        assertThat(as(alice(), this.client.get().uri("/api/v1/groups/" + group + "/roles").accept(ROLES))
                .exchange().expectBody(String.class).returnResult().getStatus().value())
                .as("rôles du groupe, au type du contrat").isEqualTo(200);

        assertThat(status(alice(), this.client.delete().uri(member))).as("retrait").isEqualTo(204);
        assertThat(status(alice(), this.client.delete().uri(member))).as("plus membre").isEqualTo(404);
        assertThat(readProject(carole())).as("carole, retirée").isEqualTo(403);
    }

    @Test
    @DisplayName("un utilisateur d'un AUTRE locataire, un groupe inconnu : 404 ; supprimer le groupe retire ses appartenances")
    void boundaries() {
        String group = createGroup(alice(), "frontieres-" + UUID.randomUUID());
        assertThat(status(alice(), this.client.put().uri("/api/v1/groups/" + group + "/users/c7-user-b")))
                .as("bob est du locataire B").isEqualTo(404);
        assertThat(status(alice(), this.client.put().uri("/api/v1/groups/" + UUID.randomUUID() + "/users/c7-user-c")))
                .as("groupe inconnu").isEqualTo(404);
        assertThat(status(alice(), this.client.get().uri("/api/v1/groups/" + UUID.randomUUID() + "/roles").accept(ROLES)))
                .as("rôles d'un groupe inconnu").isEqualTo(404);

        assertThat(status(alice(), this.client.put().uri("/api/v1/groups/" + group + "/users/c7-user-c"))).isEqualTo(204);
        FullContext.sql("insert into s_iam.role_assignment(id, tenant_id, role_id, principal_id, principal_type, resource_id, resource_type, created, updated) values "
                + "('" + UUID.randomUUID() + "', '" + TENANT_A + "', '0000-0000-0000-0007', '" + group + "', 'group', '" + PROJECT_A + "', 'project', now(), now())");
        assertThat(status(alice(), this.client.delete().uri("/api/v1/groups/" + group))).isEqualTo(202);
        assertThat(FullContext.queryString("select count(*)::text from s_iam.role_assignment where principal_type = 'group' and principal_id = '" + group + "'"))
                .as("affectations du groupe supprimé").isEqualTo("0");
        assertThat(FullContext.queryString("select count(*)::text from s_iam.group_member where group_id = '" + group + "'"))
                .as("appartenances du groupe supprimé").isEqualTo("0");
    }
}
