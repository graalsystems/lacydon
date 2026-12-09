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
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code POST /projects/{project_id}/imports/oozie} (ADR 0105, lot H5) dans le vrai contexte : essai à blanc (rien
 * d'écrit), application (jobs puis workflow, tâches référencées par id), réimport idempotent (mêmes objets), XML hostile
 * refusé en 400, droit d'écrire le projet exigé avant la lecture du corps.
 */
class OozieImportContextTest extends FullContextTest {

    static final String TENANT_A = FullContext.TENANT_A;
    static final String PROJECT = "c7-projet-a";
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final String prefix = "oz-" + UUID.randomUUID().toString().substring(0, 8);

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
        FullContext.sql("insert into s_system.instance_type(id, cpus, family, generation, gpus, memory, storage) values "
                + "('oz-s', 1, 'oz', 1, 0, '2048MB', '10240MB') on conflict do nothing");
    }

    @AfterEach
    void clean() {
        FullContext.sql("delete from s_system.workflow where name like '" + this.prefix + "%'",
                "delete from s_system.job where name like '" + this.prefix + "%'",
                "delete from s_system.instance_type where id = 'oz-s'");
    }

    private String body(boolean dryRun) {
        String workflow = """
                <workflow-app xmlns=\\"uri:oozie:workflow:0.5\\" name=\\"w\\"><start to=\\"f\\"/>\
                <fork name=\\"f\\"><path start=\\"a\\"/><path start=\\"b\\"/></fork>\
                <action name=\\"a\\"><shell xmlns=\\"uri:oozie:shell-action:0.3\\"><exec>date</exec></shell><ok to=\\"j\\"/><error to=\\"k\\"/></action>\
                <action name=\\"b\\"><shell xmlns=\\"uri:oozie:shell-action:0.3\\"><exec>hostname</exec></shell><ok to=\\"j\\"/><error to=\\"k\\"/></action>\
                <join name=\\"j\\" to=\\"c\\"/>\
                <action name=\\"c\\"><pig><script>x.pig</script></pig><ok to=\\"fin\\"/><error to=\\"k\\"/></action>\
                <kill name=\\"k\\"><message>x</message></kill><end name=\\"fin\\"/></workflow-app>""";
        return "{\"workflow_xml\":\"" + workflow + "\",\"name_prefix\":\"" + this.prefix + "\",\"instance_type\":\"oz-s\",\"identity_id\":\"" + FullContext.IDENTITY_A + "\",\"dry_run\":" + dryRun + "}";
    }

    private EntityExchangeResult<String> post(String token, String body) {
        return this.client.post().uri("/api/v1/projects/" + PROJECT + "/imports/oozie")
                .accept(MediaType.ALL).contentType(MediaType.APPLICATION_JSON)
                .header("X-Tenant", TENANT_A).header("Authorization", "Bearer " + token)
                .bodyValue(body).exchange().expectBody(String.class).returnResult();
    }

    private static String owner() {
        return FullContext.userToken(FullContext.REALM_A, "sub-a");
    }

    @Test
    @DisplayName("essai à blanc : 200, rapport (2 jobs prévus, pig non traduit), rien d'écrit ; puis application 201 et réimport 200 idempotent")
    void dryRunApplyReimport() {
        EntityExchangeResult<String> dry = post(owner(), body(true));
        assertThat(dry.getStatus().value()).as(dry.getResponseBody()).isEqualTo(200);
        JsonNode report = JSON.readTree(dry.getResponseBody());
        assertThat(report.get("dry_run").asBoolean()).isTrue();
        assertThat(report.get("jobs").size()).isEqualTo(2);
        assertThat(report.get("untranslated").toString()).contains("pig");
        assertThat(FullContext.queryString("select count(*)::text from s_system.job where name like '" + this.prefix + "%'")).isEqualTo("0");

        EntityExchangeResult<String> applied = post(owner(), body(false));
        assertThat(applied.getStatus().value()).as(applied.getResponseBody()).isEqualTo(201);
        JsonNode first = JSON.readTree(applied.getResponseBody());
        String jobId = first.get("jobs").get(0).get("id").asString();
        String workflowId = first.get("workflow").get("id").asString();
        assertThat(FullContext.queryString("select count(*)::text from s_system.job where name like '" + this.prefix + "%'")).isEqualTo("2");
        assertThat(FullContext.queryString("select tasks::text from s_system.workflow where id = '" + workflowId + "'"))
                .contains(jobId);

        EntityExchangeResult<String> again = post(owner(), body(false));
        assertThat(again.getStatus().value()).as(again.getResponseBody()).isEqualTo(200);
        JsonNode second = JSON.readTree(again.getResponseBody());
        assertThat(second.get("workflow").get("id").asString()).isEqualTo(workflowId);
        assertThat(second.get("jobs").get(0).get("created").asBoolean()).isFalse();
        assertThat(FullContext.queryString("select count(*)::text from s_system.job where name like '" + this.prefix + "%'")).isEqualTo("2");
    }

    @Test
    @DisplayName("XML hostile (DOCTYPE, XXE) : 400 nommé, rien d'écrit ; sans droit sur le projet : refusé avant la lecture du corps")
    void hostileAndRights() {
        EntityExchangeResult<String> xxe = post(owner(), "{\"workflow_xml\":\"<!DOCTYPE w [<!ENTITY x SYSTEM \\\"file:///etc/passwd\\\">]><workflow-app>&x;</workflow-app>\",\"dry_run\":false,\"instance_type\":\"oz-s\"}");
        assertThat(xxe.getStatus().value()).as(xxe.getResponseBody()).isEqualTo(400);
        assertThat(xxe.getResponseBody()).contains("INVALID_DEFINITION").doesNotContain("root:");

        EntityExchangeResult<String> stranger = post(FullContext.userToken(FullContext.REALM_A, "sub-c"), "{pas du json");
        assertThat(stranger.getStatus().value()).as(stranger.getResponseBody()).isIn(403, 404);
    }
}
