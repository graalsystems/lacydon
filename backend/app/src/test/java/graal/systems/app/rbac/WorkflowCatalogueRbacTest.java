package graal.systems.app.rbac;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.app.context.FullContext;
import graal.systems.app.context.FullContextTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Le catalogue des roles et la creation d'un workflow, sur le <strong>vrai</strong> contexte
 * (chaine de securite, RBAC en base, migrations Liquibase dont {@code iam-updates-0.9-data}).
 *
 * <p>Symetrie avec les jobs : Tenant Privileged (0002) porte {@code /workflow/*} comme il porte
 * {@code /job/*}. La creation reste verifiee au niveau du LOCATAIRE ({@code /workflow/create} sur
 * {@code tenant}) : un Project Contributor (0005), affecte au projet, n'y a pas droit. Depuis le
 * 2026-12-11 ({@code iam-updates-1.14}), il lit, modifie et supprime les workflows du projet, sans les créer.</p>
 */
class WorkflowCatalogueRbacTest extends FullContextTest {

    static final String TENANT_A = FullContext.TENANT_A;
    static final String REALM_A = FullContext.REALM_A;
    static final String PROJECT_A = "c7-projet-a";

    static final String TENANT_PRIVILEGED = "0000-0000-0000-0002";
    static final String PROJECT_CONTRIBUTOR = "0000-0000-0000-0005";

    /**
     * Deux utilisateurs du locataire A, propres a ce test (les utilisateurs du seed sont partages) :
     * des UTILISATEURS et non des clients, comme sur dev — un client doit en plus nommer le
     * proprietaire de la ressource (MISSING_OWNER), ce que le contrat d'un workflow ne porte pas.
     */
    static final String PRIVILEGED = "wf-user-privilegie";
    static final String CONTRIBUTOR = "wf-user-contributeur";

    static final MediaType WORKFLOW = MediaType.parseMediaType("application/vnd.graal.systems.v1.workflow+json");

    @BeforeEach
    void assignments() {
        FullContext.seedTwoTenants();
        FullContext.sql("insert into s_iam.\"user\"(id, tenant_id, remote_user_id, username, password, email, locked, created, updated) values "
                + "('" + PRIVILEGED + "', '" + TENANT_A + "', 'sub-wf-p', 'paul', '***************', 'paul@graal.test', false, now(), now()), "
                + "('" + CONTRIBUTOR + "', '" + TENANT_A + "', 'sub-wf-k', 'katia', '***************', 'katia@graal.test', false, now(), now()) "
                + "on conflict do nothing");
        FullContext.sql("insert into s_iam.role_assignment(id, tenant_id, role_id, principal_id, principal_type, resource_id, resource_type, created, updated) values "
                + "('wf-ra-privilegie', '" + TENANT_A + "', '" + TENANT_PRIVILEGED + "', '" + PRIVILEGED + "', 'user', '" + TENANT_A + "', 'tenant', now(), now()), "
                + "('wf-ra-contributeur', '" + TENANT_A + "', '" + PROJECT_CONTRIBUTOR + "', '" + CONTRIBUTOR + "', 'user', '" + PROJECT_A + "', 'project', now(), now()) "
                + "on conflict do nothing");
    }

    @Test
    @DisplayName("le catalogue seede donne /workflow/* a Tenant Privileged ; Project Contributor lit, modifie, supprime, sans creer")
    void theSeededCatalogueIsSymmetricWithJobs() {
        assertThat(FullContext.queryString("select string_agg(permission, ',' order by permission) from s_iam.permission where role_id = '"
                + TENANT_PRIVILEGED + "' and permission in ('/job/*', '/workflow/*')"))
                .isEqualTo("/job/*,/workflow/*");
        assertThat(FullContext.queryString("select count(*) from s_iam.permission where role_id = '"
                + PROJECT_CONTRIBUTOR + "' and permission like '/workflow/%'"))
                .isEqualTo("3");
        assertThat(FullContext.queryString("select count(*) from s_iam.permission where role_id = '"
                + PROJECT_CONTRIBUTOR + "' and permission in ('/workflow/create', '/workflow/*')"))
                .isEqualTo("0");
    }

    @Test
    @DisplayName("un Tenant Privileged cree un workflow dans un projet de son locataire")
    void aTenantPrivilegedCreatesAWorkflow() {
        this.client.post().uri("/api/v1/projects/" + PROJECT_A + "/workflows")
                .header("Authorization", "Bearer " + FullContext.userToken(REALM_A, "sub-wf-p"))
                .header("X-Tenant", TENANT_A)
                .contentType(WORKFLOW)
                .accept(MediaType.ALL)
                .bodyValue(body("wf-du-privilegie"))
                .exchange()
                .expectBody(String.class)
                .consumeWith(result -> assertThat(result.getStatus().value())
                        .as("reponse : %s", result.getResponseBody())
                        .isEqualTo(201));
    }

    @Test
    @DisplayName("un Project Contributor ne cree pas de workflow : le droit est verifie sur le locataire")
    void aProjectContributorIsRefused() {
        this.client.post().uri("/api/v1/projects/" + PROJECT_A + "/workflows")
                .header("Authorization", "Bearer " + FullContext.userToken(REALM_A, "sub-wf-k"))
                .header("X-Tenant", TENANT_A)
                .contentType(WORKFLOW)
                .accept(MediaType.ALL)
                .bodyValue(body("wf-du-contributeur"))
                .exchange()
                .expectStatus().is4xxClientError();
        assertThat(FullContext.queryString("select count(*) from s_system.workflow where name = 'wf-du-contributeur'"))
                .isEqualTo("0");
    }

    private static Map<String, Object> body(String name) {
        return Map.of("name", name, "description", "catalogue", "identity_id", FullContext.IDENTITY_A, "tasks", List.of());
    }
}
