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
 * Trois 500 relevés par WritesAreRealTest (2026-10-03), rendus nommés :
 * <ul>
 *   <li>un workflow SANS planification ({@code schedule}, facultatif au contrat) ne se modifiait pas ;</li>
 *   <li>changer le type d'un job passait EN SILENCE (le refus était construit puis jeté) ;</li>
 *   <li>retirer les options d'un job sortait en NPE.</li>
 * </ul>
 */
class WriteValidationContextTest extends FullContextTest {

    static final String TENANT_A = FullContext.TENANT_A;
    static final MediaType PATCH = MediaType.parseMediaType("application/json-patch+json");
    static final MediaType JOB = MediaType.parseMediaType("application/vnd.graal.systems.v1.job+json");
    static final MediaType WORKFLOW = MediaType.parseMediaType("application/vnd.graal.systems.v1.workflow+json");

    private final String job = "valid-job-" + UUID.randomUUID();
    private final String workflow = "valid-wf-" + UUID.randomUUID();

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
        FullContext.sql("insert into s_system.job(id, identity_id, scope, tenant_id, project_id, created, description, max_retries, metadata, labels, "
                        + "name, notifications, libraries, secrets, options, parameters, schedule, timeout_seconds, updated, owner, is_continuous) values "
                        + "('" + this.job + "', '" + FullContext.IDENTITY_A + "', 'user', '" + TENANT_A + "', 'c7-projet-a', now(), 'd', 0, '{}', '{}', "
                        + "'" + this.job + "', '{}', '[]', '[]', '{\"type\":\"bash\",\"lines\":[\"echo\"]}', '[]', null, 0, now(), 'c7-user-a', false)",
                "insert into s_system.workflow(id, tenant_id, project_id, identity_id, name, description, created, updated, owner, tasks, notifications, parameters, metadata, labels, schedule) values "
                        + "('" + this.workflow + "', '" + TENANT_A + "', 'c7-projet-a', '" + FullContext.IDENTITY_A + "', '" + this.workflow + "', 'd', now(), now(), 'c7-user-a', '[]', '{}', '{}', '{}', '{}', null)");
    }

    @AfterEach
    void clean() {
        FullContext.sql("delete from s_system.job where id = '" + this.job + "'", "delete from s_system.workflow where id = '" + this.workflow + "'");
    }

    private EntityExchangeResult<String> patch(String uri, MediaType accept, String body) {
        return this.client.patch().uri(uri).accept(accept).contentType(PATCH)
                .header("X-Tenant", TENANT_A).header("Authorization", "Bearer " + FullContext.userToken(FullContext.REALM_A, "sub-a"))
                .bodyValue(body).exchange().expectBody(String.class).returnResult();
    }

    @Test
    @DisplayName("un workflow sans planification se modifie (200, plus 500)")
    void aWorkflowWithoutScheduleIsPatched() {
        EntityExchangeResult<String> r = patch("/api/v1/workflows/" + this.workflow, WORKFLOW, "[{\"op\":\"replace\",\"path\":\"/description\",\"value\":\"modifié\"}]");
        assertThat(r.getStatus().value()).as(r.getResponseBody()).isEqualTo(200);
        assertThat(FullContext.queryString("select description from s_system.workflow where id = '" + this.workflow + "'")).isEqualTo("modifié");
    }

    @Test
    @DisplayName("changer le type d'un job : 400 JOB_INVALID, et rien n'est écrit")
    void aJobTypeDoesNotChange() {
        EntityExchangeResult<String> r = patch("/api/v1/jobs/" + this.job, JOB, "[{\"op\":\"replace\",\"path\":\"/options\",\"value\":{\"type\":\"python\",\"module\":\"m\"}}]");
        assertThat(r.getStatus().value()).as(r.getResponseBody()).isEqualTo(400);
        assertThat(r.getResponseBody()).contains("JOB_INVALID");
        assertThat(FullContext.queryString("select options from s_system.job where id = '" + this.job + "'")).contains("bash");
    }

    @Test
    @DisplayName("retirer les options d'un job : 400 MISSING_PARAMETER, pas 500")
    void removingJobOptionsIsNamed() {
        EntityExchangeResult<String> r = patch("/api/v1/jobs/" + this.job, JOB, "[{\"op\":\"remove\",\"path\":\"/options\"}]");
        assertThat(r.getStatus().value()).as(r.getResponseBody()).isEqualTo(400);
        assertThat(r.getResponseBody()).contains("MISSING_PARAMETER");
    }
}
