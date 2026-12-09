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

import static org.assertj.core.api.Assertions.assertThat;

/**
 * L'annuaire du locataire ({@code GET /users}, {@code /users/{id}}, {@code /groups},
 * {@code /groups/{id}}) se lit sous {@code /user/read} — ou {@code /group/read} pour les groupes — sur
 * le locataire (2026-10-03). Avant, tout jeton du locataire le lisait, y compris l'identité d'un job.
 */
class DirectoryReadContextTest extends FullContextTest {

    static final String TENANT_A = FullContext.TENANT_A;
    static final MediaType USER = MediaType.parseMediaType("application/vnd.graal.systems.v1.user+json");
    static final MediaType GROUP = MediaType.parseMediaType("application/vnd.graal.systems.v1.group+json");

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
        // dora : Tenant Member (CommonRoles.TENANT_MEMBER, porte /user/read) du locataire A.
        FullContext.sql(
                "insert into s_iam.\"user\"(id, tenant_id, remote_user_id, username, password, email, locked, created, updated) values "
                        + "('c7-user-d', '" + TENANT_A + "', 'sub-d', 'dora', '***************', 'dora@graal.test', false, now(), now()) on conflict do nothing",
                "insert into s_iam.role_assignment(id, tenant_id, role_id, principal_id, principal_type, resource_id, resource_type, created, updated) values "
                        + "('c7-ra-d', '" + TENANT_A + "', '0000-0000-0000-0003', 'c7-user-d', 'user', '" + TENANT_A + "', 'tenant', now(), now()) on conflict do nothing",
                "insert into s_iam.\"group\"(id, tenant_id, name, created, updated, locked) values "
                        + "('c7-groupe-a', '" + TENANT_A + "', 'groupe A', now(), now(), false) on conflict do nothing");
    }

    private int get(String token, String uri, MediaType accept) {
        return this.client.get().uri(uri).accept(accept)
                .header("Authorization", "Bearer " + token).header("X-Tenant", TENANT_A)
                .exchange().expectBody(String.class).returnResult().getStatus().value();
    }

    @Test
    @DisplayName("sans affectation : 403 sur l'annuaire, sauf sa propre fiche")
    void withoutAssignmentOnlyOneself() {
        String carole = FullContext.userToken(FullContext.REALM_A, "sub-c");
        assertThat(get(carole, "/api/v1/users", USER)).as("liste").isEqualTo(403);
        assertThat(get(carole, "/api/v1/users/c7-user-a", USER)).as("fiche d'alice").isEqualTo(403);
        assertThat(get(carole, "/api/v1/users/c7-user-c", USER)).as("sa fiche").isEqualTo(200);
        assertThat(get(carole, "/api/v1/groups", GROUP)).as("groupes").isEqualTo(403);
        assertThat(get(carole, "/api/v1/groups/c7-groupe-a", GROUP)).as("un groupe").isEqualTo(403);
    }

    @Test
    @DisplayName("Tenant Member (/user/read) et Tenant Administrator lisent l'annuaire et les groupes")
    void membersReadTheDirectory() {
        for (String subject : new String[]{"sub-d", "sub-a"}) {
            String token = FullContext.userToken(FullContext.REALM_A, subject);
            assertThat(get(token, "/api/v1/users", USER)).as("%s : liste", subject).isEqualTo(200);
            assertThat(get(token, "/api/v1/users/c7-user-c", USER)).as("%s : fiche de carole", subject).isEqualTo(200);
            assertThat(get(token, "/api/v1/groups", GROUP)).as("%s : groupes", subject).isEqualTo(200);
            assertThat(get(token, "/api/v1/groups/c7-groupe-a", GROUP)).as("%s : un groupe", subject).isEqualTo(200);
        }
    }

    /**
     * ADR 0121 §5 : le lead d'un projet (Project Owner, {@code /project/*} donc {@code /project/grant}) lit l'annuaire
     * SANS Tenant Member, directement ou par un groupe ; un Project Contributor (pas de {@code /project/grant}) non. Rien
     * d'autre du locataire ne s'ouvre : la liste de ses projets reste celle de ses affectations, la fiche d'un autre
     * utilisateur reste fermée.
     */
    @Test
    @DisplayName("ADR 0121 §5 : un Project Owner sans Tenant Member lit /users et /groups (aussi par un groupe) ; un Project Contributor non")
    void aProjectLeadReadsTheDirectory() {
        FullContext.sql(
                "insert into s_iam.\"user\"(id, tenant_id, remote_user_id, username, password, email, locked, created, updated) values "
                        + "('c7-user-po', '" + TENANT_A + "', 'sub-po', 'scim-lead-paul', '***************', 'scim-lead-paul@graal.test', false, now(), now()), "
                        + "('c7-user-pc', '" + TENANT_A + "', 'sub-pc', 'scim-lead-pia', '***************', 'scim-lead-pia@graal.test', false, now(), now()), "
                        + "('c7-user-pg', '" + TENANT_A + "', 'sub-pg', 'scim-lead-gus', '***************', 'scim-lead-gus@graal.test', false, now(), now()) on conflict do nothing",
                // Paul : Project Owner du projet A ; Pia : Project Contributor du projet A ; Gus : membre d'un groupe Project Owner.
                "insert into s_iam.role_assignment(id, tenant_id, role_id, principal_id, principal_type, resource_id, resource_type, created, updated) values "
                        + "('c7-ra-po', '" + TENANT_A + "', '0000-0000-0000-0004', 'c7-user-po', 'user', 'c7-projet-a', 'project', now(), now()), "
                        + "('c7-ra-pc', '" + TENANT_A + "', '0000-0000-0000-0005', 'c7-user-pc', 'user', 'c7-projet-a', 'project', now(), now()), "
                        + "('c7-ra-pg', '" + TENANT_A + "', '0000-0000-0000-0004', 'c7-groupe-leads', 'group', 'c7-projet-a', 'project', now(), now()) "
                        + "on conflict do nothing",
                "insert into s_iam.\"group\"(id, tenant_id, name, created, updated, locked) values "
                        + "('c7-groupe-leads', '" + TENANT_A + "', 'leads', now(), now(), false) on conflict do nothing",
                "insert into s_iam.group_member(tenant_id, group_id, user_id, created) values "
                        + "('" + TENANT_A + "', 'c7-groupe-leads', 'c7-user-pg', now()) on conflict do nothing");
        try {
            leadsReadContributorsDoNot();
        } finally {
            FullContext.sql("delete from s_iam.role_assignment where id in ('c7-ra-po', 'c7-ra-pc', 'c7-ra-pg')",
                    "delete from s_iam.group_member where group_id = 'c7-groupe-leads'",
                    "delete from s_iam.\"group\" where id = 'c7-groupe-leads'",
                    "delete from s_iam.\"user\" where id in ('c7-user-po', 'c7-user-pc', 'c7-user-pg')");
        }
    }

    private void leadsReadContributorsDoNot() {
        for (String lead : new String[]{"sub-po", "sub-pg"}) {
            String token = FullContext.userToken(FullContext.REALM_A, lead);
            assertThat(get(token, "/api/v1/users", USER)).as("%s : /users", lead).isEqualTo(200);
            assertThat(get(token, "/api/v1/groups", GROUP)).as("%s : /groups", lead).isEqualTo(200);
            assertThat(get(token, "/api/v1/groups/c7-groupe-a", GROUP)).as("%s : un groupe", lead).isEqualTo(200);
            assertThat(get(token, "/api/v1/users/c7-user-c", USER)).as("%s : la fiche d'un autre reste fermée", lead).isEqualTo(403);
        }
        String body = this.client.get().uri("/api/v1/users").accept(USER)
                .header("Authorization", "Bearer " + FullContext.userToken(FullContext.REALM_A, "sub-po")).header("X-Tenant", TENANT_A)
                .exchange().expectBody(String.class).returnResult().getResponseBody();
        assertThat(body).contains("carole@graal.test");

        String contributor = FullContext.userToken(FullContext.REALM_A, "sub-pc");
        assertThat(get(contributor, "/api/v1/users", USER)).as("contributeur : /users").isEqualTo(403);
        assertThat(get(contributor, "/api/v1/groups", GROUP)).as("contributeur : /groups").isEqualTo(403);
        assertThat(get(contributor, "/api/v1/groups/c7-groupe-a", GROUP)).as("contributeur : un groupe").isEqualTo(403);
    }

    @Test
    @DisplayName("un jeton machine sans affectation (identité d'un job) ne lit plus l'annuaire")
    void aMachineTokenWithoutRoleIsRefused() {
        String machine = FullContext.clientToken(FullContext.REALM_A, "un-job");
        assertThat(get(machine, "/api/v1/users", USER)).isEqualTo(403);
        assertThat(get(machine, "/api/v1/groups", GROUP)).isEqualTo(403);
    }
}
