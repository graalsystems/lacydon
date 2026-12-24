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
 * Governance imports (ADR 0105, lot H9) in the REAL context: Ranger returns proposals and writes nothing
 * (no assignment created); Atlas creates the missing terms when applying and leaves those that exist; a
 * user without assignment is refused (403) before the body is read.
 */
class GovernanceImportContextTest extends FullContextTest {

    static final String TENANT_A = FullContext.TENANT_A;
    static final String PROJECT = "c7-project-a";
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final String prefix = "gi" + UUID.randomUUID().toString().substring(0, 8);

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
    }

    @AfterEach
    void clean() {
        FullContext.sql("delete from s_meta.glossary_term where name like '" + this.prefix + "%'");
    }

    private EntityExchangeResult<String> post(String uri, String token, String body) {
        return this.client.post().uri("/api/v1" + uri)
                .accept(MediaType.ALL).contentType(MediaType.APPLICATION_JSON)
                .header("X-Tenant", TENANT_A).header("Authorization", "Bearer " + token)
                .bodyValue(body).exchange().expectBody(String.class).returnResult();
    }

    private static String admin() {
        return FullContext.userToken(FullContext.REALM_A, "sub-a");
    }

    private static String stranger() {
        return FullContext.userToken(FullContext.REALM_A, "sub-c");
    }

    @Test
    @DisplayName("Ranger: proposals (bucket, catalog), mask not translated, no assignment written; without the permission: 403")
    void ranger() {
        String export = """
                {"policies":[
                 {"name":"read-ventes","service":"cm_hive","serviceType":"hive","isEnabled":true,
                  "resources":{"database":{"values":["ventes"]},"table":{"values":["*"]},"column":{"values":["*"]}},
                  "policyItems":[{"accesses":[{"type":"select","isAllowed":true}],"users":["%s"],"groups":["analystes"]}]},
                 {"name":"raw","service":"cm_hdfs","serviceType":"hdfs",
                  "resources":{"path":{"values":["/data/raw"]}},
                  "policyItems":[{"accesses":[{"type":"read","isAllowed":true},{"type":"write","isAllowed":true}],"groups":["ingestion"]}]},
                 {"name":"mask-iban","service":"cm_hive","serviceType":"hive","policyType":1,
                  "dataMaskPolicyItems":[{"users":["x"]}]}]}""".formatted(this.prefix);
        String before = FullContext.queryString("select count(*)::text from s_iam.role_assignment where tenant_id = '" + TENANT_A + "'");
        EntityExchangeResult<String> r = post("/projects/" + PROJECT + "/imports/ranger", admin(), export);
        assertThat(r.getStatus().value()).as(r.getResponseBody()).isEqualTo(200);
        JsonNode report = JSON.readTree(r.getResponseBody());
        assertThat(report.get("dry_run").asBoolean()).isTrue();
        assertThat(report.get("proposals").size()).isEqualTo(3);
        assertThat(report.get("proposals").toString()).contains("0000-0000-0000-0049").contains("0000-0000-0000-0021")
                .contains("\"resource\":\"/data/raw\"");
        assertThat(report.get("untranslated").toString()).contains("mask");
        assertThat(FullContext.queryString("select count(*)::text from s_iam.role_assignment where tenant_id = '" + TENANT_A + "'"))
                .isEqualTo(before);
        EntityExchangeResult<String> denied = post("/projects/" + PROJECT + "/imports/ranger", stranger(), "{not json");
        assertThat(denied.getStatus().value()).as(denied.getResponseBody()).isIn(403, 404);
        assertThat(post("/projects/" + PROJECT + "/imports/ranger", admin(), "{\"policies\":3}").getStatus().value()).isEqualTo(400);
    }

    @Test
    @DisplayName("Atlas: dry run without writing, application 201 (terms created), reimport 200 (terms kept); without the permission: 403")
    void atlas() {
        String terms = """
                {"terms":[{"name":"%1$s-client","shortDescription":"Person who buys","synonyms":[{"displayText":"buyer"}]},
                          {"name":"%1$s-order","longDescription":"An order that was placed"}],
                 "classification_defs":[{"name":"PII","description":"Personal data"},{"name":"Finance"}],
                 "dry_run":%2$s}""";
        EntityExchangeResult<String> dry = post("/imports/atlas", admin(), terms.formatted(this.prefix, "true"));
        assertThat(dry.getStatus().value()).as(dry.getResponseBody()).isEqualTo(200);
        assertThat(dry.getResponseBody()).contains("\"action\":\"proposed\"").contains("\"classification\":\"pii\"")
                .contains("Finance");
        assertThat(FullContext.queryString("select count(*)::text from s_meta.glossary_term where name like '" + this.prefix + "%'"))
                .isEqualTo("0");
        EntityExchangeResult<String> applied = post("/imports/atlas", admin(), terms.formatted(this.prefix, "false"));
        assertThat(applied.getStatus().value()).as(applied.getResponseBody()).isEqualTo(201);
        assertThat(FullContext.queryString("select count(*)::text from s_meta.glossary_term where name like '" + this.prefix + "%'"))
                .isEqualTo("2");
        EntityExchangeResult<String> again = post("/imports/atlas", admin(), terms.formatted(this.prefix, "false"));
        assertThat(again.getStatus().value()).as(again.getResponseBody()).isEqualTo(200);
        assertThat(again.getResponseBody()).contains("\"action\":\"exists\"");
        assertThat(post("/imports/atlas", stranger(), "{not json").getStatus().value()).isEqualTo(403);
    }
}
