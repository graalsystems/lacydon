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
 * ADR 0111 : les trois routes de mesures (run, noms du job, série du job) suivent le droit de lire le job.
 * Un membre sans affectation ne lit rien ; un autre locataire n'y voit pas le job du premier.
 */
class MeasuresContextTest extends FullContextTest {

    private final String job = "ctx-mesures-job-" + UUID.randomUUID();
    private final String run = "ctx-mesures-run-" + UUID.randomUUID();

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
        FullContext.sql("insert into s_system.job(id, identity_id, scope, tenant_id, project_id, created, description, max_retries, metadata, labels, "
                + "name, notifications, libraries, secrets, options, parameters, schedule, timeout_seconds, updated, owner, is_continuous) values "
                + "('" + this.job + "', null, 'user', '" + FullContext.TENANT_A + "', 'c7-projet-a', now(), 'mesures', 0, '{}', '{}', "
                + "'" + this.job + "', '{}', '[]', '[]', '{\"type\":\"bash\",\"lines\":[\"echo bonjour\"]}', '[]', null, 0, now(), 'c7-user-a', false)");
        FullContext.sql("insert into s_system.run(id, tenant_id, project_id, job_id, infrastructure_id, device_id, created, description, "
                + "is_continuous, metadata, name, owner, status, parameters, updated) values "
                + "('" + this.run + "', '" + FullContext.TENANT_A + "', 'c7-projet-a', '" + this.job + "', null, null, "
                + "now(), 'mesures', false, '{}', 'mesures', 'c7-user-a', 'succeeded', '[]', now())");
        FullContext.sql("insert into s_system.run_metric(tenant_id, job_id, run_id, name, dims, value, unit, at) values "
                + "('" + FullContext.TENANT_A + "', '" + this.job + "', '" + this.run + "', 'dbt.nodes', '{}', 12, 'count', now())");
    }

    @AfterEach
    void clean() {
        FullContext.sql("delete from s_system.run_metric where job_id = '" + this.job + "'",
                "delete from s_system.run where job_id = '" + this.job + "'",
                "delete from s_system.job where id = '" + this.job + "'");
    }

    private EntityExchangeResult<String> get(String tenant, String realm, String subject, String path) {
        return this.client.get().uri("/api/v1/jobs/" + this.job + path).accept(MediaType.APPLICATION_JSON)
                .header("X-Tenant", tenant).header("Authorization", "Bearer " + FullContext.userToken(realm, subject))
                .exchange().expectBody(String.class).returnResult();
    }

    private String[] paths() {
        return new String[] {"/runs/" + this.run + "/measures", "/measures", "/measures/dbt.nodes"};
    }

    @Test
    @DisplayName("le Tenant Administrator lit les trois routes")
    void anAdministratorReads() {
        for (String path : paths()) {
            EntityExchangeResult<String> r = get(FullContext.TENANT_A, FullContext.REALM_A, "sub-a", path);
            assertThat(r.getStatus().value()).as(path + " : " + r.getResponseBody()).isEqualTo(200);
            assertThat(r.getResponseBody()).as(path).contains("dbt.nodes");
        }
    }

    @Test
    @DisplayName("un membre sans affectation sur le projet ne lit aucune des trois routes")
    void aMemberWithoutRightReadsNothing() {
        for (String path : paths()) {
            EntityExchangeResult<String> r = get(FullContext.TENANT_A, FullContext.REALM_A, "sub-c", path);
            assertThat(r.getStatus().value()).as(path + " : " + r.getResponseBody()).isIn(403, 404);
            assertThat(String.valueOf(r.getResponseBody())).as(path).doesNotContain("dbt.nodes");
        }
    }

    @Test
    @DisplayName("un utilisateur d'un autre locataire ne lit rien, même en visant le locataire du job")
    void anotherTenantReadsNothing() {
        for (String path : paths()) {
            EntityExchangeResult<String> r = get(FullContext.TENANT_A, FullContext.REALM_B, "sub-b", path);
            assertThat(r.getStatus().value()).as(path + " : " + r.getResponseBody()).isIn(401, 403, 404);
            assertThat(String.valueOf(r.getResponseBody())).as(path).doesNotContain("dbt.nodes");
            EntityExchangeResult<String> own = get(FullContext.TENANT_B, FullContext.REALM_B, "sub-b", path);
            assertThat(own.getStatus().value()).as(path + " (son locataire) : " + own.getResponseBody()).isEqualTo(404);
        }
    }
}
