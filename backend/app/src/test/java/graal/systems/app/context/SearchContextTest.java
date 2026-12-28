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
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Global search ({@code GET /search}) in the real context (ADR 0043), with the return conditions
 * of ADR 0026: each result is filtered by the read permission of its type, never a
 * {@code secret}, an {@code identity} or a {@code user}, and nothing from another tenant.
 *
 * <p>The characters, in tenant A: alice (Tenant Administrator), felix (Project Reader of the
 * "visible" project and of it alone), carole (no assignment); bob administers tenant B.
 * Each test searches for a term of its own: the database is shared by the whole JVM.</p>
 */
class SearchContextTest extends FullContextTest {

    static final String TENANT_A = FullContext.TENANT_A;
    static final String TENANT_B = FullContext.TENANT_B;
    static final String FELIX = "c7s-user-f-search";
    static final MediaType RESULT = MediaType.parseMediaType("application/vnd.graal.systems.v1.result+json");

    private final ObjectMapper json = new ObjectMapper();

    private String term;
    private String visible;
    private String hidden;
    private String jobVisible;
    private String jobHidden;
    private String layer;
    private String database;
    private String table;
    private String projectB;

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
        String run = UUID.randomUUID().toString().substring(0, 8);
        this.term = "zorglub" + run;
        this.visible = "c7r-project-v-" + run;
        this.hidden = "c7r-project-h-" + run;
        this.jobVisible = "c7r-job-v-" + run;
        this.jobHidden = "c7r-job-h-" + run;
        this.layer = "c7r-layer-" + run;
        this.database = "c7r-db-" + run;
        this.table = "c7r-table-" + run;
        this.projectB = "c7r-project-b-" + run;
        FullContext.sql(
                "insert into s_iam.\"user\"(id, tenant_id, remote_user_id, username, password, email, locked, created, updated) values "
                        + "('" + FELIX + "', '" + TENANT_A + "', 'sub-f-search', 'felix-" + this.term + "', '***************', 'felix-search@graal.test', false, now(), now()) "
                        + "on conflict do nothing",
                "insert into s_system.project(id, tenant_id, name, description, scope, created, updated, locked, favorite, badge, owner) values "
                        + "('" + this.visible + "', '" + TENANT_A + "', 'Forecasts " + this.term + "', 'the 2026 sales', 'user', now(), now(), false, false, '#0a0a0a', 'c7-user-a'), "
                        + "('" + this.hidden + "', '" + TENANT_A + "', 'Payroll " + this.term + "', 'confidential', 'user', now(), now(), false, false, '#0a0a0a', 'c7-user-a'), "
                        + "('" + this.projectB + "', '" + TENANT_B + "', 'Project B " + this.term + "', 'at B', 'user', now(), now(), false, false, '#0b0b0b', 'c7-user-b')",
                job(this.jobVisible, this.visible, "entrainement-" + this.term),
                job(this.jobHidden, this.hidden, "compute-payroll"),
                "update s_system.job set description = 'computes the payroll " + this.term + "' where id = '" + this.jobHidden + "'",
                "insert into s_meta.layer(id, tenant_id, name, technical_name, description, created, updated, metadata) values "
                        + "('" + this.layer + "', '" + TENANT_A + "', 'Catalogue " + this.term + "', 'cat_" + run + "', 'raw', now(), now(), '{}')",
                "insert into s_meta.database(id, tenant_id, layer_id, name, technical_name, description, created, updated, metadata) values "
                        + "('" + this.database + "', '" + TENANT_A + "', '" + this.layer + "', 'base_" + this.term + "', 'base_" + run + "', null, now(), now(), '{}')",
                "insert into s_meta.\"table\"(id, tenant_id, database_id, name, technical_name, description, uri, type, created, updated, metadata) values "
                        + "('" + this.table + "', '" + TENANT_A + "', '" + this.database + "', 'orders', 't_" + run + "', 'the orders " + this.term + "', "
                        + "'{}', 'external', now(), now(), '{}')",
                // What must NEVER come out, even to the administrator: a secret, an identity, a user.
                "insert into s_system.secret(id, tenant_id, name, data, created, updated, labels) values "
                        + "('c7r-secret-" + run + "', '" + TENANT_A + "', 'secret-" + this.term + "', 'enc:v1:xxxx', now(), now(), '{}')",
                "insert into s_iam.identity(id, tenant_id, type, name, description, secret, created, updated, labels, metadata, locked) values "
                        + "('c7r-identity-" + run + "', '" + TENANT_A + "', 'internal', 'identity-" + this.term + "', 'x', 'y', now(), now(), '{}', '{}', false)",
                // felix: Project Reader of the visible project, and of it alone
                "insert into s_iam.role_assignment(id, tenant_id, role_id, principal_id, principal_type, resource_id, resource_type, created, updated) values "
                        + "('" + UUID.randomUUID() + "', '" + TENANT_A + "', '0000-0000-0000-0007', '" + FELIX + "', 'user', '" + this.visible + "', 'project', now(), now())");
    }

    /** The database is shared by every context test, and no root key opens this value: the rotation would count it as failed. */
    @AfterEach
    void removeTheUnreadableSecret() {
        FullContext.sql("delete from s_system.secret where name = 'secret-" + this.term + "'");
    }

    private static String job(String id, String project, String name) {
        return "insert into s_system.job(id, identity_id, scope, tenant_id, project_id, created, description, max_retries, metadata, labels, "
                + "name, notifications, libraries, secrets, options, parameters, schedule, timeout_seconds, updated, owner, is_continuous) values "
                + "('" + id + "', '" + FullContext.IDENTITY_A + "', 'user', '" + TENANT_A + "', '" + project + "', now(), 'search', 0, '{}', '{}', "
                + "'" + name + "', '{}', '[]', '[]', '{\"type\":\"bash\"}', '[]', null, 0, now(), 'c7-user-a', false)";
    }

    // --- tooling -----------------------------------------------------------------------------

    private EntityExchangeResult<String> search(String token, String tenant, String q) {
        return this.client.get().uri(b -> b.path("/api/v1/search").queryParam("q", q).build())
                .header("Authorization", "Bearer " + token).header("X-Tenant", tenant)
                .accept(RESULT)
                .exchange().expectBody(String.class).returnResult();
    }

    private JsonNode ok(EntityExchangeResult<String> result) {
        assertThat(result.getStatus().value()).as(result.getResponseBody()).isEqualTo(200);
        return this.json.readTree(result.getResponseBody());
    }

    private static List<String> ids(JsonNode results) {
        List<String> ids = new ArrayList<>();
        results.forEach(r -> ids.add(r.get("type").asString() + ":" + r.get("result").get("id").asString()));
        return ids;
    }

    private static List<String> types(JsonNode results) {
        List<String> types = new ArrayList<>();
        results.forEach(r -> types.add(r.get("type").asString()));
        return types;
    }

    private static String alice() {
        return FullContext.userToken(FullContext.REALM_A, "sub-a");
    }

    // --- cas -----------------------------------------------------------------------------------

    @Test
    @DisplayName("the administrator finds the term's projects, jobs, catalog, database and table — never a secret, an identity or a user")
    void theAdministratorFindsEverySearchableTypeAndNothingElse() {
        JsonNode results = ok(search(alice(), TENANT_A, this.term));
        assertThat(ids(results)).contains(
                "project:" + this.visible, "project:" + this.hidden,
                "job:" + this.jobVisible, "job:" + this.jobHidden,
                "catalog:" + this.layer, "database:" + this.database, "table:" + this.table);
        assertThat(types(results)).doesNotContain("secret", "identity", "user");
        assertThat(ids(results)).as("nothing from tenant B").doesNotContain("project:" + this.projectB);

        JsonNode table = null;
        for (JsonNode r : results) {
            if (("table:" + this.table).equals(r.get("type").asString() + ":" + r.get("result").get("id").asString())) {
                table = r.get("result");
            }
        }
        assertThat(table).isNotNull();
        assertThat(table.get("layer_id").asString()).as("the console link").isEqualTo(this.layer);
        assertThat(table.get("database_id").asString()).isEqualTo(this.database);
    }

    @Test
    @DisplayName("a project reader only sees what they read: their project and its jobs, nothing from the neighboring project or the catalog")
    void aProjectReaderOnlySeesWhatHeCanRead() {
        String felix = FullContext.userToken(FullContext.REALM_A, "sub-f-search");
        JsonNode results = ok(search(felix, TENANT_A, this.term));
        assertThat(ids(results)).containsExactlyInAnyOrder("project:" + this.visible, "job:" + this.jobVisible);

        // The term only appears in the DESCRIPTION of the hidden job: it is still not returned.
        assertThat(ids(ok(search(felix, TENANT_A, "computes payroll")))).doesNotContain("job:" + this.jobHidden);
        assertThat(ids(ok(search(alice(), TENANT_A, "computes payroll " + this.term)))).contains("job:" + this.jobHidden);
    }

    @Test
    @DisplayName("without an assignment: no result; another tenant: nothing from A; token from another realm: refused")
    void noAssignmentNoResultAndTenantsAreIsolated() {
        String carole = FullContext.userToken(FullContext.REALM_A, "sub-c");
        assertThat(ok(search(carole, TENANT_A, this.term))).isEmpty();

        String bob = FullContext.userToken(FullContext.REALM_B, "sub-b");
        assertThat(ids(ok(search(bob, TENANT_B, this.term)))).containsExactly("project:" + this.projectB);
        assertThat(search(bob, TENANT_A, this.term).getStatus().value() / 100).as("realm B token on A").isEqualTo(4);
    }

    @Test
    @DisplayName("substring in the middle of a name, case ignored; missing term: 400; metacharacters taken literally")
    void substringsCaseAndHostileInput() {
        String middle = this.term.substring(3).toUpperCase();
        assertThat(ids(ok(search(alice(), TENANT_A, middle)))).contains("project:" + this.visible);

        assertThat(search(alice(), TENANT_A, "  ").getStatus().value()).isEqualTo(400);
        assertThat(search(alice(), TENANT_A, "x".repeat(201)).getStatus().value()).isEqualTo(400);
        // A "%" does not act as a wildcard, an apostrophe breaks nothing.
        assertThat(ok(search(alice(), TENANT_A, "%" + this.term.substring(0, 2) + "%' or '1'='1"))).isEmpty();
        assertThat(ok(search(alice(), TENANT_A, "&|!:*()"))).isEmpty();
    }
}
