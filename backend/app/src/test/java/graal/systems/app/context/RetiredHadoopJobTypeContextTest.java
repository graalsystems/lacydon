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
 * L'ancien type de job {@code hadoop} (bridge du legacy, jetons du run écrits dans le journal) est retiré par
 * l'ADR 0105, lot H0 : créer, modifier ou lancer un tel job répond 501 {@code feature_disabled}
 * ({@code job-type/hadoop}), et rien n'est écrit ; un job déjà en base se relit toujours (le schéma reste au contrat).
 */
class RetiredHadoopJobTypeContextTest extends FullContextTest {

    static final String TENANT_A = FullContext.TENANT_A;
    static final MediaType PATCH = MediaType.parseMediaType("application/json-patch+json");
    static final MediaType JOB = MediaType.parseMediaType("application/vnd.graal.systems.v1.job+json");
    static final MediaType JOBRUN = MediaType.parseMediaType("application/vnd.graal.systems.v1.jobrun+json");

    static final String INFRA_A = "rh-infra-a";

    private final String job = "hadoop-job-" + UUID.randomUUID();
    private final String created = "hadoop-new-" + UUID.randomUUID();

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
        FullContext.sql("insert into s_system.job(id, identity_id, scope, tenant_id, project_id, created, description, max_retries, metadata, labels, "
                + "name, notifications, libraries, secrets, options, parameters, schedule, timeout_seconds, updated, owner, is_continuous) values "
                + "('" + this.job + "', '" + FullContext.IDENTITY_A + "', 'user', '" + TENANT_A + "', 'c7-projet-a', now(), 'd', 0, '{}', '{}', "
                + "'" + this.job + "', '{}', '[]', '[]', '{\"type\":\"hadoop\",\"command\":\"true\"}', '[]', null, 0, now(), 'c7-user-a', false)",
                "insert into s_system.infrastructure(id, tenant_id, type, location, country, name, description, target, labels, "
                        + "created, updated, allowed_instance_types, metadata, locked) values "
                        + "('" + INFRA_A + "', '" + TENANT_A + "', 'private', 'eu-west-3', 'FR', 'Infrastructure H0', "
                        + "'H0', '{\"type\":\"admin\"}', '{}', now(), now(), '[]', '{}', false) on conflict do nothing");
    }

    @AfterEach
    void clean() {
        FullContext.sql("delete from s_system.run where job_id = '" + this.job + "'",
                "delete from s_system.job where id = '" + this.job + "' or name = '" + this.created + "'",
                // base partagée : une infrastructure « admin » de A laissée là ferait échouer le ménage d'autres tests
                "delete from s_system.infrastructure where id = '" + INFRA_A + "'");
    }

    private String token() {
        return "Bearer " + FullContext.userToken(FullContext.REALM_A, "sub-a");
    }

    private static void assertRetired(EntityExchangeResult<String> r) {
        assertThat(r.getStatus().value()).as(r.getResponseBody()).isEqualTo(501);
        assertThat(r.getResponseBody()).contains("feature_disabled").contains("job-type/hadoop");
    }

    @Test
    @DisplayName("créer un job hadoop : 501 job-type/hadoop, aucune ligne écrite")
    void creationIsRefused() {
        EntityExchangeResult<String> r = this.client.post().uri("/api/v1/projects/c7-projet-a/jobs")
                .accept(JOB).contentType(JOB).header("X-Tenant", TENANT_A).header("Authorization", token())
                .bodyValue("{\"name\":\"" + this.created + "\",\"options\":{\"type\":\"hadoop\",\"command\":\"true\"}}")
                .exchange().expectBody(String.class).returnResult();
        assertRetired(r);
        assertThat(FullContext.queryString("select count(*)::text from s_system.job where name = '" + this.created + "'")).isEqualTo("0");
    }

    @Test
    @DisplayName("modifier un job hadoop déjà en base : 501, la description ne change pas")
    void updateIsRefused() {
        EntityExchangeResult<String> r = this.client.patch().uri("/api/v1/jobs/" + this.job).accept(JOB).contentType(PATCH)
                .header("X-Tenant", TENANT_A).header("Authorization", token())
                .bodyValue("[{\"op\":\"replace\",\"path\":\"/description\",\"value\":\"modifié\"}]")
                .exchange().expectBody(String.class).returnResult();
        assertRetired(r);
        assertThat(FullContext.queryString("select description from s_system.job where id = '" + this.job + "'")).isEqualTo("d");
    }

    @Test
    @DisplayName("lancer un job hadoop déjà en base : 501, aucun run")
    void runIsRefused() {
        EntityExchangeResult<String> r = this.client.post().uri("/api/v1/jobs/" + this.job + "/runs").accept(JOBRUN).contentType(JOBRUN)
                .header("X-Tenant", TENANT_A).header("Authorization", token())
                .bodyValue("{\"infrastructure_id\":\"" + INFRA_A + "\"}")
                .exchange().expectBody(String.class).returnResult();
        assertRetired(r);
        assertThat(FullContext.queryString("select count(*)::text from s_system.run where job_id = '" + this.job + "'")).isEqualTo("0");
    }

    @Test
    @DisplayName("lire un job hadoop déjà en base : toujours 200")
    void readStillWorks() {
        EntityExchangeResult<String> r = this.client.get().uri("/api/v1/jobs/" + this.job).accept(JOB)
                .header("X-Tenant", TENANT_A).header("Authorization", token())
                .exchange().expectBody(String.class).returnResult();
        assertThat(r.getStatus().value()).as(r.getResponseBody()).isEqualTo(200);
        assertThat(r.getResponseBody()).contains("\"type\":\"hadoop\"");
    }
}
