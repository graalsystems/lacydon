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

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * La carte des droits (2026-10-05) : tout membre lisait TOUTES les affectations du locataire (qui a quel rôle
 * sur quoi). Désormais : la liste globale à /tenant/admin ; les affectations d'une ressource entières à qui peut
 * la partager (/project/grant : le Project Owner) ou à /tenant/admin, sinon les SIENNES seulement.
 */
class AssignmentsReadContextTest extends FullContextTest {

    static final MediaType LIST = MediaType.parseMediaType("application/vnd.graal.systems.v1.roleprincipalassignment+json");
    static final MediaType ASSIGNMENT = MediaType.parseMediaType("application/vnd.graal.systems.v1.assignment+json");
    static final String PROJECT = "c7-projet-a";

    private final String caroleOnProject = "ra-carole-" + UUID.randomUUID();
    private final String identityOnProject = "ra-identite-" + UUID.randomUUID();

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
    }

    @AfterEach
    void clean() {
        FullContext.sql("delete from s_iam.role_assignment where id in ('" + this.caroleOnProject + "', '" + this.identityOnProject + "')");
    }

    private void assign(String carolesRole) {
        FullContext.sql("insert into s_iam.role_assignment(id, tenant_id, role_id, principal_id, principal_type, resource_id, resource_type, created, updated) values "
                + "('" + this.caroleOnProject + "', '" + FullContext.TENANT_A + "', '" + carolesRole + "', 'c7-user-c', 'user', '" + PROJECT + "', 'project', now(), now()), "
                + "('" + this.identityOnProject + "', '" + FullContext.TENANT_A + "', '0000-0000-0000-0007', '" + FullContext.IDENTITY_A + "', 'client', '" + PROJECT + "', 'project', now(), now())");
    }

    private EntityExchangeResult<String> get(String subject, String uri) {
        // Tampon relevé : la carte de TENANT_A grossit avec les tests du contexte partagé (cf. GraalApplicationContextTest).
        return this.client.mutate().codecs(c -> c.defaultCodecs().maxInMemorySize(4 * 1024 * 1024)).build().get().uri(uri).accept(uri.matches(".*/assignments/[^?]+$") ? ASSIGNMENT : LIST)
                .header("X-Tenant", FullContext.TENANT_A).header("Authorization", "Bearer " + FullContext.userToken(FullContext.REALM_A, subject))
                .exchange().expectBody(String.class).returnResult();
    }

    @Test
    @DisplayName("le Project Owner (qui peut partager) voit toutes les affectations du projet")
    void anOwnerSeesTheWholeProjectMap() {
        assign("0000-0000-0000-0004");
        EntityExchangeResult<String> r = get("sub-c", "/api/v1/assignments?resource_type=project&resource_id=" + PROJECT);
        assertThat(r.getStatus().value()).as(r.getResponseBody()).isEqualTo(200);
        assertThat(r.getResponseBody()).contains(this.caroleOnProject).contains(this.identityOnProject);
    }

    @Test
    @DisplayName("un Project Reader (qui ne peut pas partager) n'y voit que SES affectations")
    void aReaderSeesOnlyHisOwn() {
        assign("0000-0000-0000-0007");
        EntityExchangeResult<String> r = get("sub-c", "/api/v1/assignments?resource_type=project&resource_id=" + PROJECT);
        assertThat(r.getStatus().value()).as(r.getResponseBody()).isEqualTo(200);
        assertThat(r.getResponseBody()).contains(this.caroleOnProject).doesNotContain(this.identityOnProject);
        assertThat(get("sub-c", "/api/v1/assignments/" + this.caroleOnProject).getStatus().value()).as("la sienne").isEqualTo(200);
        assertThat(get("sub-c", "/api/v1/assignments/" + this.identityOnProject).getStatus().value()).as("celle d'un autre").isEqualTo(404);
    }

    @Test
    @DisplayName("la liste globale : 403 pour un membre, 200 pour le Tenant Administrator")
    void theGlobalMapIsForTheTenantAdministrator() {
        assign("0000-0000-0000-0004");
        assertThat(get("sub-c", "/api/v1/assignments").getStatus().value()).isEqualTo(403);
        EntityExchangeResult<String> admin = get("sub-a", "/api/v1/assignments");
        assertThat(admin.getStatus().value()).as(admin.getResponseBody()).isEqualTo(200);
        assertThat(admin.getResponseBody()).contains(this.caroleOnProject).contains(this.identityOnProject);
    }
}
