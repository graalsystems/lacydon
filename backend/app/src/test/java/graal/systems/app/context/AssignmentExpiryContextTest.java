package graal.systems.app.context;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.ai.adapter.AgentRepositoryAdapter;
import graal.systems.core.Tenant;
import graal.systems.iam.adapter.MfaAdministratorsAdapter;
import graal.systems.iam.adapter.RoleRepositoryAdapter;
import graal.systems.security.rbac.RbacService;
import graal.systems.system.iceberg.PolarisCatalog;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.reactive.server.EntityExchangeResult;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ADR 0134: a role assignment may have an end date. The right stops at that instant with no job running,
 * for every reader of the table; granting again replaces the date; the tenant keeps a permanent
 * administrator.
 */
class AssignmentExpiryContextTest extends FullContextTest {

    static final MediaType ASSIGNMENT = MediaType.parseMediaType("application/vnd.graal.systems.v1.assignment+json");
    static final MediaType LIST = MediaType.parseMediaType("application/vnd.graal.systems.v1.roleprincipalassignment+json");
    static final MediaType ROLES = MediaType.parseMediaType("application/vnd.graal.systems.v1.roleassignment+json");
    static final MediaType PROJECT = MediaType.parseMediaType("application/vnd.graal.systems.v1.project+json");
    static final MediaType RESULT = MediaType.parseMediaType("application/vnd.graal.systems.v1.result+json");

    static final String ADMINISTRATOR = "0000-0000-0000-0001";
    static final String PROJECT_READER = "0000-0000-0000-0007";
    static final String TENANT = FullContext.TENANT_A;

    private final ObjectMapper json = new ObjectMapper();

    @Autowired
    private MfaAdministratorsAdapter mfaAdministrators;
    @Autowired
    private AgentRepositoryAdapter agents;
    @Autowired
    private RbacService rbac;
    @Autowired
    private RoleRepositoryAdapter assignments;

    private String run;
    private String user;
    private String subject;
    private String project;
    private String group;

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
        this.run = UUID.randomUUID().toString().substring(0, 8);
        this.user = "exp-user-" + this.run;
        this.subject = "exp-sub-" + this.run;
        this.project = "exp-project-" + this.run;
        this.group = "exp-group-" + this.run;
        FullContext.sql(
                "insert into s_iam.\"user\"(id, tenant_id, remote_user_id, username, password, email, locked, created, updated) values "
                        + "('" + this.user + "', '" + TENANT + "', '" + this.subject + "', 'exp-" + this.run + "', '***************', 'exp-"
                        + this.run + "@graal.test', false, now(), now())",
                "insert into s_system.project(id, tenant_id, name, description, scope, created, updated, locked, favorite, badge, owner) values "
                        + "('" + this.project + "', '" + TENANT + "', 'quokka" + this.run + "', 'expiry', 'user', now(), now(), false, false, "
                        + "'#0a0a0a', 'c7-user-a')",
                "insert into s_iam.group(id, tenant_id, name, description, created, updated, labels, metadata, locked) values "
                        + "('" + this.group + "', '" + TENANT + "', 'exp-group-" + this.run + "', 'x', now(), now(), '{}', '{}', false)",
                "insert into s_iam.group_member(tenant_id, group_id, user_id, created) values "
                        + "('" + TENANT + "', '" + this.group + "', '" + this.user + "', now())");
    }

    /** The context is shared: nothing of this class stays, and alice is again the permanent administrator. */
    @AfterEach
    void clean() {
        FullContext.sql(
                "delete from s_iam.role_assignment where tenant_id = '" + TENANT + "' and (principal_id in ('" + this.user + "', '"
                        + this.group + "') or resource_id = '" + this.project + "')",
                "update s_iam.role_assignment set expires_at = null where id = 'c7-ra-a'",
                "delete from s_iam.group_member where group_id = '" + this.group + "'",
                "delete from s_iam.group where id = '" + this.group + "'",
                "delete from s_system.project where id = '" + this.project + "'",
                "delete from s_iam.\"user\" where id = '" + this.user + "'");
    }

    // --- tooling -----------------------------------------------------------------------------

    private static String alice() {
        return FullContext.userToken(FullContext.REALM_A, "sub-a");
    }

    private String me() {
        return FullContext.userToken(FullContext.REALM_A, this.subject);
    }

    private EntityExchangeResult<String> get(String token, String uri, MediaType accept) {
        return this.client.mutate().codecs(c -> c.defaultCodecs().maxInMemorySize(4 * 1024 * 1024)).build()
                .get().uri(uri).accept(accept).header("X-Tenant", TENANT).header("Authorization", "Bearer " + token)
                .exchange().expectBody(String.class).returnResult();
    }

    private EntityExchangeResult<String> grant(String token, String roleId, String principalType, String principalId,
                                               String resourceType, String resourceId, Instant expiresAt) {
        String body = "{\"role_id\":\"" + roleId + "\",\"principal_type\":\"" + principalType + "\",\"principal_id\":\"" + principalId
                + "\",\"resource_type\":\"" + resourceType + "\",\"resource_id\":\"" + resourceId + "\""
                + (expiresAt == null ? "" : ",\"expires_at\":\"" + expiresAt + "\"") + "}";
        return this.client.post().uri("/api/v1/assignments").contentType(ASSIGNMENT).accept(ASSIGNMENT)
                .header("X-Tenant", TENANT).header("Authorization", "Bearer " + token)
                .bodyValue(body).exchange().expectBody(String.class).returnResult();
    }

    private EntityExchangeResult<String> onProject(String principalType, String principalId, Instant expiresAt) {
        return grant(alice(), PROJECT_READER, principalType, principalId, "project", this.project, expiresAt);
    }

    private JsonNode created(EntityExchangeResult<String> r) {
        assertThat(r.getStatus().value()).as(r.getResponseBody()).isEqualTo(201);
        return this.json.readTree(r.getResponseBody());
    }

    private static void refused(EntityExchangeResult<String> r, String code) {
        assertThat(r.getStatus().value()).as(r.getResponseBody()).isEqualTo(400);
        assertThat(r.getResponseBody()).contains("\"" + code + "\"");
    }

    private static Instant in(long amount, ChronoUnit unit) {
        return Instant.now().plus(amount, unit).truncatedTo(ChronoUnit.MILLIS);
    }

    /**
     * The date of a granted right is brought to two seconds ahead, then waited for: the checks made
     * before do not race against it on a loaded machine. Nothing but the clock of the database moves.
     */
    private static void letExpire(String assignmentId) {
        FullContext.sql("update s_iam.role_assignment set expires_at = now() + interval '2 seconds' where id = '"
                + assignmentId + "'");
        try {
            Thread.sleep(2500);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private boolean reads() {
        return get(me(), "/api/v1/projects/" + this.project, PROJECT).getStatus().is2xxSuccessful();
    }

    private boolean listed() {
        return get(me(), "/api/v1/projects?size=200", PROJECT).getResponseBody() instanceof String body && body.contains(this.project);
    }

    private boolean found() {
        EntityExchangeResult<String> r = get(me(), "/api/v1/search?q=quokka" + this.run, RESULT);
        assertThat(r.getStatus().value()).as(r.getResponseBody()).isEqualTo(200);
        return r.getResponseBody().contains(this.project);
    }

    private int rows(String principalId) {
        return Integer.parseInt(FullContext.queryString("select count(*) from s_iam.role_assignment where tenant_id = '" + TENANT
                + "' and principal_id = '" + principalId + "'"));
    }

    private static Tenant tenant() {
        Tenant tenant = new Tenant();
        tenant.setId(TENANT);
        return tenant;
    }

    // --- a right that ends -----------------------------------------------------------------------

    @Test
    @DisplayName("a right that ends in two seconds works, then does not: read, list, search, /users/{id}/roles — no job runs")
    void aRightStopsAtItsDate() {
        assertThat(reads()).isFalse();
        Instant end = in(1, ChronoUnit.HOURS);
        JsonNode granted = created(onProject("user", this.user, end));
        assertThat(Instant.parse(granted.get("expires_at").asString())).isEqualTo(end);
        assertThat(granted.has("expired")).isFalse();
        assertThat(reads()).as("before the date").isTrue();
        assertThat(listed()).isTrue();
        assertThat(found()).isTrue();
        assertThat(get(alice(), "/api/v1/users/" + this.user + "/roles", ROLES).getResponseBody()).contains(this.project);

        String id = granted.get("id").asString();
        letExpire(id);

        assertThat(reads()).as("after the date").isFalse();
        assertThat(listed()).isFalse();
        assertThat(found()).isFalse();
        assertThat(get(alice(), "/api/v1/users/" + this.user + "/roles", ROLES).getResponseBody()).doesNotContain(this.project);
        // The row is still there, for whoever manages it.
        EntityExchangeResult<String> managed = get(alice(), "/api/v1/assignments?resource_type=project&resource_id=" + this.project, LIST);
        assertThat(managed.getResponseBody()).contains(id).contains("\"expired\":true");
        assertThat(get(alice(), "/api/v1/assignments/" + id, ASSIGNMENT).getResponseBody()).contains("\"expired\":true");
        assertThat(get(alice(), "/api/v1/assignments", LIST).getResponseBody()).contains(id);
    }

    @Test
    @DisplayName("through a group too")
    void aRightOfAGroupStopsAtItsDate() {
        String id = created(onProject("group", this.group, in(1, ChronoUnit.HOURS))).get("id").asString();
        assertThat(reads()).isTrue();
        assertThat(found()).isTrue();
        letExpire(id);
        assertThat(reads()).isFalse();
        assertThat(listed()).isFalse();
        assertThat(found()).isFalse();
    }

    // --- the date itself -------------------------------------------------------------------------

    @Test
    @DisplayName("a date in the past or more than five years ahead: 400, nothing written; without the right to grant: 403 first")
    void theDateIsBounded() {
        refused(onProject("user", this.user, in(-1, ChronoUnit.MINUTES)), "ASSIGNMENT_EXPIRY_INVALID");
        refused(onProject("user", this.user, in(5 * 366 + 2, ChronoUnit.DAYS)), "ASSIGNMENT_EXPIRY_INVALID");
        assertThat(rows(this.user)).isZero();
        assertThat(grant(me(), PROJECT_READER, "user", this.user, "project", this.project, in(-1, ChronoUnit.MINUTES))
                .getStatus().value()).isEqualTo(403);
    }

    @Test
    @DisplayName("granting again replaces the date: longer, shorter, none; an expired row is revived, or deleted")
    void grantingAgainReplacesTheDate() {
        String id = created(onProject("user", this.user, in(1, ChronoUnit.DAYS))).get("id").asString();

        Instant later = in(30, ChronoUnit.DAYS);
        JsonNode longer = created(onProject("user", this.user, later));
        assertThat(longer.get("id").asString()).isEqualTo(id);
        assertThat(Instant.parse(longer.get("expires_at").asString())).isEqualTo(later);

        Instant sooner = in(1, ChronoUnit.HOURS);
        assertThat(Instant.parse(created(onProject("user", this.user, sooner)).get("expires_at").asString())).isEqualTo(sooner);

        JsonNode permanent = created(onProject("user", this.user, null));
        assertThat(permanent.get("id").asString()).isEqualTo(id);
        assertThat(permanent.has("expires_at")).isFalse();
        assertThat(rows(this.user)).isEqualTo(1);

        FullContext.sql("update s_iam.role_assignment set expires_at = now() - interval '1 hour', created = now() - interval '2 days' "
                + "where id = '" + id + "'");
        assertThat(reads()).isFalse();
        JsonNode revived = created(onProject("user", this.user, null));
        assertThat(revived.get("id").asString()).isEqualTo(id);
        assertThat(Instant.parse(revived.get("created").asString())).as("a new grant: a new date")
                .isAfter(Instant.now().minus(1, ChronoUnit.HOURS));
        assertThat(reads()).isTrue();

        FullContext.sql("update s_iam.role_assignment set expires_at = now() - interval '1 hour' where id = '" + id + "'");
        this.client.delete().uri("/api/v1/assignments/" + id).header("X-Tenant", TENANT)
                .header("Authorization", "Bearer " + alice()).exchange().expectStatus().isAccepted();
        assertThat(rows(this.user)).isZero();
    }

    @Test
    @DisplayName("two grants of the same right at once leave one row, with one of the two dates")
    void concurrentGrantsLeaveOneRow() {
        for (int attempt = 0; attempt < 5; attempt++) {
            Instant first = in(1, ChronoUnit.DAYS);
            Instant second = in(2, ChronoUnit.DAYS);
            List<Integer> statuses = Flux.just(first, second)
                    .flatMap(end -> Mono.fromCallable(() -> onProject("user", this.user, end).getStatus().value())
                            .subscribeOn(Schedulers.boundedElastic()), 2)
                    .collectList().block(Duration.ofSeconds(30));
            assertThat(statuses).containsOnly(201);
            assertThat(rows(this.user)).isEqualTo(1);
            String stored = FullContext.queryString("select (extract(epoch from expires_at) * 1000)::bigint from s_iam.role_assignment "
                    + "where principal_id = '" + this.user + "'");
            assertThat(Long.parseLong(stored)).isIn(first.toEpochMilli(), second.toEpochMilli());
            FullContext.sql("delete from s_iam.role_assignment where principal_id = '" + this.user + "'");
        }
    }

    // --- the last administrator ------------------------------------------------------------------

    private EntityExchangeResult<String> administrator(String principalType, String principalId, Instant expiresAt) {
        return grant(alice(), ADMINISTRATOR, principalType, principalId, "tenant", TENANT, expiresAt);
    }

    private long permanentAdministrators() {
        return Long.parseLong(FullContext.queryString("select count(*) from s_iam.role_assignment where tenant_id = '" + TENANT
                + "' and role_id = '" + ADMINISTRATOR + "' and resource_id = '" + TENANT + "' and expires_at is null "
                + "and principal_id in ('c7-user-a', '" + this.user + "', '" + this.group + "')"));
    }

    @Test
    @DisplayName("the last permanent administrator gets no end date; with another permanent one, it can")
    void theLastAdministratorKeepsNoEndDate() {
        refused(administrator("user", "c7-user-a", in(1, ChronoUnit.DAYS)), "ASSIGNMENT_LAST_ADMINISTRATOR");
        // A dated administrator besides is fine, and does not count as the other permanent one.
        created(administrator("user", this.user, in(1, ChronoUnit.DAYS)));
        refused(administrator("user", "c7-user-a", in(1, ChronoUnit.DAYS)), "ASSIGNMENT_LAST_ADMINISTRATOR");
        // A permanent one whose account the directory closed cannot sign in: it does not count either, alone or in a group.
        created(administrator("user", this.user, null));
        created(administrator("group", this.group, null));
        FullContext.sql("update s_iam.\"user\" set locked = true where id = '" + this.user + "'");
        refused(administrator("user", "c7-user-a", in(1, ChronoUnit.DAYS)), "ASSIGNMENT_LAST_ADMINISTRATOR");
        FullContext.sql("update s_iam.\"user\" set locked = false where id = '" + this.user + "'",
                "delete from s_iam.role_assignment where principal_type = 'user' and principal_id = '" + this.user + "'");
        // A group with a member who can sign in counts.
        created(administrator("user", "c7-user-a", in(1, ChronoUnit.DAYS)));
        // ... and it is then the last one.
        refused(administrator("group", this.group, in(1, ChronoUnit.DAYS)), "ASSIGNMENT_LAST_ADMINISTRATOR");
    }

    @Test
    @DisplayName("two permanent administrators dated at the same time: only one of the two writes passes")
    void concurrentDatesDoNotCountOnEachOther() {
        created(administrator("user", this.user, null));
        for (int attempt = 0; attempt < 5; attempt++) {
            List<Integer> statuses = Flux.just("c7-user-a", this.user)
                    .flatMap(principal -> Mono.fromCallable(() -> grant(me(), ADMINISTRATOR, "user", principal, "tenant", TENANT,
                                    in(1, ChronoUnit.DAYS)).getStatus().value())
                            .subscribeOn(Schedulers.boundedElastic()), 2)
                    .collectList().block(Duration.ofSeconds(30));
            assertThat(statuses).containsExactlyInAnyOrder(201, 400);
            assertThat(permanentAdministrators()).isEqualTo(1);
            FullContext.sql("update s_iam.role_assignment set expires_at = null where tenant_id = '" + TENANT
                    + "' and role_id = '" + ADMINISTRATOR + "' and principal_id in ('c7-user-a', '" + this.user + "')");
        }
    }

    // --- the other readers of the table ----------------------------------------------------------

    private void rowFor(String roleId, String principalType, String principalId, String resourceType, String resourceId, String end) {
        FullContext.sql("insert into s_iam.role_assignment(id, tenant_id, role_id, principal_id, principal_type, resource_id, "
                + "resource_type, created, updated, expires_at) values ('" + UUID.randomUUID() + "', '" + TENANT + "', '" + roleId
                + "', '" + principalId + "', '" + principalType + "', '" + resourceId + "', '" + resourceType + "', now(), now(), "
                + end + ")");
    }

    private List<String> administratorAccounts() {
        return this.mfaAdministrators.findAdministratorAccounts(tenant()).collectList().block(Duration.ofSeconds(10));
    }

    @Test
    @DisplayName("two-factor: an expired administrator, direct or through a group, is no longer listed")
    void mfaReadsTheActiveAssignments() {
        for (String[] principal : new String[][]{{"user", this.user}, {"group", this.group}}) {
            rowFor(ADMINISTRATOR, principal[0], principal[1], "tenant", TENANT, "now() + interval '1 hour'");
            assertThat(administratorAccounts()).contains(this.subject);
            FullContext.sql("update s_iam.role_assignment set expires_at = now() - interval '1 second' where principal_id = '"
                    + principal[1] + "'");
            assertThat(administratorAccounts()).contains("sub-a").doesNotContain(this.subject);
        }
    }

    @Test
    @DisplayName("agents: an expired right on an identity no longer makes it the user's")
    void agentsReadTheActiveAssignments() {
        String principal = "exp-agent-" + this.run;
        rowFor(PROJECT_READER, "user", this.user, "identity", principal, "now() + interval '1 hour'");
        assertThat(this.agents.ownsPrincipal(TENANT, this.user, principal).block(Duration.ofSeconds(10))).isTrue();
        FullContext.sql("update s_iam.role_assignment set expires_at = now() - interval '1 second' where resource_id = '" + principal + "'");
        assertThat(this.agents.ownsPrincipal(TENANT, this.user, principal).block(Duration.ofSeconds(10))).isFalse();
    }

    @Test
    @DisplayName("Polaris projection: an expired administrator has no catalog right left to project")
    void thePolarisProjectionReadsTheActiveAssignments() {
        PolarisCatalog catalog = new PolarisCatalog(null, null, null, this.rbac, null, null);
        rowFor(ADMINISTRATOR, "group", this.group, "tenant", TENANT, "now() + interval '1 hour'");
        assertThat(projected(catalog)).isNotEmpty();
        FullContext.sql("update s_iam.role_assignment set expires_at = now() - interval '1 second' where principal_id = '" + this.group + "'");
        assertThat(projected(catalog)).isEmpty();
    }

    private Set<?> projected(PolarisCatalog catalog) {
        Mono<Set<?>> rights = ReflectionTestUtils.invokeMethod(catalog, "desiredFor", tenant(), this.user);
        return rights.block(Duration.ofSeconds(10));
    }

    @Test
    @DisplayName("the sweep's queries: what ended since a given instant, and the purge of what ended long ago")
    void theSweepFindsAndPurges() {
        Instant before = this.assignments.databaseNow().block(Duration.ofSeconds(10));
        rowFor(ADMINISTRATOR, "user", this.user, "tenant", TENANT, "now()");
        rowFor(PROJECT_READER, "user", this.user, "project", this.project, "now() - interval '91 days'");
        rowFor(PROJECT_READER, "group", this.group, "project", this.project, "now() - interval '89 days'");
        Instant after = this.assignments.databaseNow().block(Duration.ofSeconds(10));
        List<String> tenants = new ArrayList<>(this.assignments.findTenantsWithAdministratorExpired(before, after)
                .collectList().block(Duration.ofSeconds(10)));
        assertThat(tenants).containsExactly(TENANT);
        assertThat(this.assignments.findTenantsWithAdministratorExpired(after, after.plusSeconds(60)).collectList()
                .block(Duration.ofSeconds(10))).isEmpty();

        this.assignments.deleteRoleAssignmentsExpiredBefore(after.minus(90, ChronoUnit.DAYS)).block(Duration.ofSeconds(10));
        assertThat(rows(this.user)).isEqualTo(1);
        assertThat(rows(this.group)).isEqualTo(1);
    }
}
