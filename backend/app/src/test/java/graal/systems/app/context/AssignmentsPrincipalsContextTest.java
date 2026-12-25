/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */
package graal.systems.app.context;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * GET /assignments on 1 200 assignments, on the real database: the principals are read by sets of ids
 * (one statement per kind and per 500), and never those of another tenant.
 */
class AssignmentsPrincipalsContextTest extends FullContextTest {

    private static final String A = FullContext.TENANT_A;
    private static final String B = FullContext.TENANT_B;
    /** 600 users, 250 groups, 150 identities, 100 applications, 95 clients set up by hand, 5 foreign principals. */
    private static final int TOTAL = 1200;

    private final ListAppender<ILoggingEvent> queries = new ListAppender<>();

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
        clean();
        FullContext.sql(
                "insert into s_iam.\"user\"(id, tenant_id, username, password, email, locked, created, updated) "
                        + "select 'c10-user-' || i, '" + A + "', 'c10-user-' || i, '***************', 'c10-' || i || '@graal.test', false, timestamp '2026-01-01', timestamp '2026-01-01' from generate_series(1, 600) i",
                "insert into s_iam.\"group\"(id, tenant_id, name, locked, created, updated) "
                        + "select 'c10-group-' || i, '" + A + "', 'c10-group-' || i, false, timestamp '2026-01-01', timestamp '2026-01-01' from generate_series(1, 250) i",
                "insert into s_iam.identity(id, tenant_id, type, name, secret, locked, created, updated) "
                        + "select 'c10-identity-' || i, '" + A + "', 'internal', 'c10-identity-' || i, 'c10-never-returned', false, timestamp '2026-01-01', timestamp '2026-01-01' from generate_series(1, 150) i",
                "insert into s_iam.application(id, tenant_id, remote_application_id, name, user_id, created, updated) "
                        + "select 'c10-app-' || i, '" + A + "', 'c10-remote-' || i, 'c10-app-' || i, 'c7-user-a', timestamp '2026-01-01', timestamp '2026-01-01' from generate_series(1, 100) i",
                // the principals of tenant B, which assignments of tenant A name by their id
                "insert into s_iam.\"user\"(id, tenant_id, username, password, email, locked, created, updated) values "
                        + "('c10-user-foreign', '" + B + "', 'c10-foreign-name-user', '***************', 'c10-f@graal.test', false, timestamp '2026-01-01', timestamp '2026-01-01')",
                "insert into s_iam.\"group\"(id, tenant_id, name, locked, created, updated) values "
                        + "('c10-group-foreign', '" + B + "', 'c10-foreign-name-group', false, timestamp '2026-01-01', timestamp '2026-01-01')",
                "insert into s_iam.identity(id, tenant_id, type, name, secret, locked, created, updated) values "
                        + "('c10-identity-foreign', '" + B + "', 'internal', 'c10-foreign-name-identity', 'c10-never-returned', false, timestamp '2026-01-01', timestamp '2026-01-01')",
                "insert into s_iam.application(id, tenant_id, remote_application_id, name, user_id, created, updated) values "
                        + "('c10-app-foreign', '" + B + "', 'c10-remote-foreign', 'c10-foreign-name-app', 'c7-user-b', timestamp '2026-01-01', timestamp '2026-01-01')");
        assign(1, 600, "'user'", "'c10-user-' || i");
        assign(601, 850, "'group'", "'c10-group-' || (i - 600)");
        assign(851, 900, "'identity'", "'c10-identity-' || (i - 850)");
        assign(901, 1000, "'client'", "'c10-identity-' || (i - 850)");
        assign(1001, 1100, "'client'", "'c10-app-' || (i - 1000)");
        assign(1101, 1195, "'client'", "'c10-nobody-' || (i - 1100)");
        assign(1196, 1196, "'user'", "'c10-user-foreign'");
        assign(1197, 1197, "'group'", "'c10-group-foreign'");
        assign(1198, 1198, "'identity'", "'c10-identity-foreign'");
        assign(1199, 1199, "'client'", "'c10-identity-foreign'");
        assign(1200, 1200, "'client'", "'c10-app-foreign'");
    }

    private static void assign(int from, int to, String type, String principal) {
        // one resource per line (unique constraint), one second apart: the order of the list is the order of i, reversed
        FullContext.sql("insert into s_iam.role_assignment(id, tenant_id, role_id, principal_id, principal_type, resource_id, resource_type, created, updated) "
                + "select 'c10-ra-' || lpad(i::text, 4, '0'), '" + A + "', '0000-0000-0000-0007', " + principal + ", " + type + ", 'c10-project-' || i, 'project', "
                + "timestamp '2026-01-01' + i * interval '1 second', timestamp '2026-01-01' from generate_series(" + from + ", " + to + ") i");
    }

    @AfterEach
    void clean() {
        FullContext.sql("delete from s_iam.role_assignment where id like 'c10-%'",
                "delete from s_iam.\"user\" where id like 'c10-%'",
                "delete from s_iam.\"group\" where id like 'c10-%'",
                "delete from s_iam.identity where id like 'c10-%'",
                "delete from s_iam.application where id like 'c10-%'");
    }

    @Test
    @DisplayName("1 200 assignments: five statements for the principals, the same list, nothing of another tenant")
    void theListReadsItsPrincipalsInSets() throws Exception {
        Logger r2dbc = (Logger) LoggerFactory.getLogger("io.r2dbc.postgresql.QUERY");
        Level before = r2dbc.getLevel();
        this.queries.start();
        r2dbc.addAppender(this.queries);
        r2dbc.setLevel(Level.DEBUG);
        String body;
        try {
            body = this.client.mutate().responseTimeout(Duration.ofMinutes(5))
                    .codecs(c -> c.defaultCodecs().maxInMemorySize(16 * 1024 * 1024)).build()
                    .get().uri("/api/v1/assignments").accept(AssignmentsReadContextTest.LIST)
                    .header("X-Tenant", A).header("Authorization", "Bearer " + FullContext.userToken(FullContext.REALM_A, "sub-a"))
                    .exchange().expectStatus().isOk().expectBody(String.class).returnResult().getResponseBody();
        } finally {
            r2dbc.setLevel(before);
            r2dbc.detachAppender(this.queries);
        }

        List<JsonNode> lines = new ArrayList<>();
        JsonMapper.builder().build().readTree(body).forEach(line -> {
            if (line.get("assignment").get("id").asString().startsWith("c10-")) {
                lines.add(line);
            }
        });

        // the foreign user, group and identity leave their line out, as a principal that no longer exists does
        assertThat(lines).extracting(line -> line.get("assignment").get("id").asString())
                .containsExactlyElementsOf(IntStream.iterate(TOTAL, i -> i > 0, i -> i - 1).filter(i -> i < 1196 || i > 1198)
                        .mapToObj(i -> "c10-ra-%04d".formatted(i)).toList());
        assertThat(body).doesNotContain("c10-foreign-name").doesNotContain("c10-never-returned");
        assertThat(principalOf(lines, "c10-ra-0001").get("username").asString()).isEqualTo("c10-user-1");
        assertThat(principalOf(lines, "c10-ra-0601").get("name").asString()).isEqualTo("c10-group-1");
        assertThat(principalOf(lines, "c10-ra-0851").get("name").asString()).isEqualTo("c10-identity-1");
        assertThat(principalOf(lines, "c10-ra-0901").get("name").asString()).isEqualTo("c10-identity-51");
        assertThat(principalOf(lines, "c10-ra-1001").get("name").asString()).isEqualTo("c10-app-1");
        assertThat(principalOf(lines, "c10-ra-1101").properties()).hasSize(2);
        assertThat(principalOf(lines, "c10-ra-1199").properties()).hasSize(2);
        assertThat(principalOf(lines, "c10-ra-1200").properties()).hasSize(2);

        List<String> sets = this.queries.list.stream().map(ILoggingEvent::getFormattedMessage)
                .filter(sql -> sql.contains("id = any("))
                .map(sql -> sql.replaceAll(".*from (s_iam\\.\\w+) .*", "$1")).toList();
        // users: 601 ids, two slices; then groups, identities (the clients included) and applications
        assertThat(sets).containsExactly("s_iam.user", "s_iam.user", "s_iam.group", "s_iam.identity", "s_iam.application");
        assertThat(this.queries.list).extracting(ILoggingEvent::getFormattedMessage)
                .filteredOn(sql -> sql.matches("(?s).*from s_iam\\.(user|group|identity|application) where tenant_id = \\$1 and id = \\$2.*"))
                .hasSizeLessThan(5);
    }

    private static JsonNode principalOf(List<JsonNode> lines, String assignmentId) {
        return lines.stream().filter(line -> line.get("assignment").get("id").asString().equals(assignmentId))
                .findFirst().orElseThrow().get("principal");
    }
}
