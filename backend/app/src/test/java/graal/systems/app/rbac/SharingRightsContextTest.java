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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.EntityExchangeResult;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ADR 0143: whoever holds {@code /<type>/grant} shares, and gives no more than they hold, for no longer. Real
 * users over HTTP, on PostgreSQL.
 */
class SharingRightsContextTest extends FullContextTest {

    private static final String TENANT = FullContext.TENANT_A;
    private static final String ADMIN = "sub-a";
    private static final String PROJECT = "c7-project-a";

    private static final String TENANT_ADMINISTRATOR = "0000-0000-0000-0001";
    private static final String PROJECT_OWNER = "0000-0000-0000-0004";
    private static final String PROJECT_READER = "0000-0000-0000-0007";
    private static final String JOB_CONTRIBUTOR = "0000-0000-0000-0009";
    private static final String JOB_READER = "0000-0000-0000-0010";
    private static final String BUCKET_OWNER = "0000-0000-0000-0020";
    private static final String BUCKET_CONTRIBUTOR = "0000-0000-0000-0021";
    private static final String BUCKET_READER = "0000-0000-0000-0022";
    private static final String CATALOG_CONTRIBUTOR = "0000-0000-0000-0048";
    private static final String CATALOG_READER = "0000-0000-0000-0049";

    private String run;
    private String sharer;
    private String other;
    private String owner;
    private String group;
    private String bucket;
    private String otherBucket;
    private String job;
    private String layer;
    private String database;
    private String table;

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
        this.run = UUID.randomUUID().toString().substring(0, 8);
        this.sharer = "sh-sharer-" + this.run;
        this.other = "sh-other-" + this.run;
        this.owner = "sh-owner-" + this.run;
        this.group = "sh-group-" + this.run;
        this.bucket = "sh-bucket-" + this.run;
        this.otherBucket = "sh-bucket2-" + this.run;
        this.job = "sh-job-" + this.run;
        this.layer = "sh-layer-" + this.run;
        this.database = "sh-db-" + this.run;
        this.table = "sh-table-" + this.run;
        FullContext.sql(user(this.sharer), user(this.other), user(this.owner),
                "insert into s_iam.\"group\"(id, tenant_id, name, created, updated, locked) values ('" + this.group + "', '" + TENANT
                        + "', '" + this.group + "', now(), now(), false)",
                "insert into s_iam.group_member(tenant_id, group_id, user_id, created) values ('" + TENANT + "', '" + this.group
                        + "', '" + this.sharer + "', now())",
                bucketRow(this.bucket), bucketRow(this.otherBucket),
                "insert into s_system.job(id, identity_id, scope, tenant_id, project_id, created, description, max_retries, metadata, labels, "
                        + "name, notifications, libraries, secrets, options, parameters, schedule, timeout_seconds, updated, owner, is_continuous) values "
                        + "('" + this.job + "', null, 'user', '" + TENANT + "', '" + PROJECT + "', now(), 'd', 0, '{}', '{}', '" + this.job
                        + "', '{}', '[]', '[]', '{\"type\":\"bash\",\"instance_type\":\"Standard_Development_D1_v1\"}', '[]', null, 0, now(), 'c7-user-a', false)",
                "insert into s_meta.layer(id, tenant_id, name, technical_name, description, created, updated, metadata) values ('" + this.layer
                        + "', '" + TENANT + "', '" + this.layer + "', '" + this.layer.replace('-', '_') + "', 'raw', now(), now(), '{}')",
                "insert into s_meta.database(id, tenant_id, layer_id, name, technical_name, description, created, updated, metadata) values ('"
                        + this.database + "', '" + TENANT + "', '" + this.layer + "', '" + this.database + "', '"
                        + this.database.replace('-', '_') + "', null, now(), now(), '{}')",
                "insert into s_meta.\"table\"(id, tenant_id, database_id, name, technical_name, description, uri, type, created, updated, metadata, "
                        + "engine_catalog, engine_namespace, engine_name, status) values ('" + this.table + "', '" + TENANT + "', '" + this.database
                        + "', '" + this.table + "', '" + this.table.replace('-', '_') + "', 'orders', 's3://sh/" + this.table
                        + "', 'external', now(), now(), '{}', 'iceberg', 'ns', '" + this.table.replace('-', '_') + "', 'active')");
    }

    @AfterEach
    void clean() {
        String all = "'%" + this.run + "%'";
        String roles = "select id from s_iam.role where name like " + all;
        FullContext.sql(
                "delete from s_iam.role_assignment where principal_id like " + all + " or resource_id like " + all
                        + " or role_id in (" + roles + ")",
                "delete from s_iam.permission where role_id in (" + roles + ")",
                "delete from s_iam.role where name like " + all,
                "delete from s_iam.group_member where group_id like " + all,
                "delete from s_iam.\"group\" where id like " + all,
                "delete from s_system.bucket where id like " + all,
                "delete from s_system.job where id like " + all,
                "delete from s_meta.\"table\" where id like " + all,
                "delete from s_meta.database where id like " + all,
                "delete from s_meta.layer where id like " + all,
                "delete from s_iam.\"user\" where id like " + all);
    }

    // --- giving ----------------------------------------------------------------------------------

    @Test
    @DisplayName("the holder of /bucket/grant gives the reader role, and no role that carries more, to others or themselves")
    void givesWhatTheyHoldAndNoMore() {
        holds(this.sharer, "bucket", this.bucket, "/bucket/read", "/bucket/grant");

        assertStatus(share(this.sharer, BUCKET_READER, "user", this.other, "bucket", this.bucket, null), 201);

        for (String recipient : new String[]{this.other, this.sharer}) {
            for (String role : new String[]{BUCKET_CONTRIBUTOR, BUCKET_OWNER, TENANT_ADMINISTRATOR, PROJECT_OWNER}) {
                EntityExchangeResult<String> refused = share(this.sharer, role, "user", recipient, "bucket", this.bucket, null);
                assertRefused(refused, "SHARE_BEYOND_OWN_RIGHTS");
            }
        }
        assertThat(share(this.sharer, BUCKET_CONTRIBUTOR, "user", this.other, "bucket", this.bucket, null).getResponseBody())
                .contains("the role also carries /bucket/create, /bucket/edit").doesNotContain("/bucket/admin");
        assertThat(share(this.sharer, BUCKET_OWNER, "user", this.other, "bucket", this.bucket, null).getResponseBody())
                .contains("/bucket/*");
        assertThat(rows(this.other)).isEqualTo(1);
        assertThat(rows(this.sharer)).isEqualTo(1);
        assertThat(FullContext.queryString("select count(*)::text from s_iam.audit_action where principal_id = '" + this.sharer
                + "' and path = '/api/v1/assignments' and result = 'DENIED'")).isEqualTo("10");
    }

    @Test
    @DisplayName("a role with a permission nobody knows, or with none, is not given")
    void anUnknownRoleIsNotGiven() {
        holds(this.sharer, "bucket", this.bucket, "/bucket/read", "/bucket/grant");

        String unknown = role("/bucket/read", "/bucket/teleport");
        EntityExchangeResult<String> refused = share(this.sharer, unknown, "user", this.other, "bucket", this.bucket, null);
        assertRefused(refused, "SHARE_BEYOND_OWN_RIGHTS");
        assertThat(refused.getResponseBody()).contains("/bucket/teleport");
        assertRefused(share(this.sharer, role(), "user", this.other, "bucket", this.bucket, null), "SHARE_BEYOND_OWN_RIGHTS");
        assertThat(rows(this.other)).isZero();
    }

    @Test
    @DisplayName("the right counts where it is held: not on another bucket nor on the organisation")
    void onlyWhereItIsHeld() {
        holds(this.sharer, "bucket", this.bucket, "/bucket/read", "/bucket/grant");

        assertRefused(share(this.sharer, BUCKET_READER, "user", this.other, "bucket", this.otherBucket, null), "UNAUTHORIZED");
        assertRefused(share(this.sharer, BUCKET_READER, "user", this.other, "tenant", TENANT, null), "UNAUTHORIZED");
        assertThat(rows(this.other)).isZero();
    }

    @Test
    @DisplayName("held on the organisation, it shares each bucket")
    void heldOnTheOrganisation() {
        holds(this.sharer, "tenant", TENANT, "/bucket/read", "/bucket/grant");

        assertStatus(share(this.sharer, BUCKET_READER, "user", this.other, "bucket", this.otherBucket, null), 201);
    }

    @Test
    @DisplayName("through a group: its members share, and give their own group nothing more")
    void throughAGroup() {
        assignRow(role("/bucket/grant"), "group", this.group, "bucket", this.bucket);
        holds(this.sharer, "bucket", this.bucket, "/bucket/read");

        assertStatus(share(this.sharer, BUCKET_READER, "user", this.other, "bucket", this.bucket, null), 201);
        assertStatus(share(this.sharer, BUCKET_READER, "group", this.group, "bucket", this.bucket, null), 201);
        assertRefused(share(this.sharer, BUCKET_CONTRIBUTOR, "group", this.group, "bucket", this.bucket, null),
                "SHARE_BEYOND_OWN_RIGHTS");
    }

    @Test
    @DisplayName("a right to share a job held on its project does not share the job; inert permissions do not block")
    void notThroughTheProject() {
        String sharing = role("/job/read", "/job/grant");
        assignRow(sharing, "user", this.sharer, "project", PROJECT);

        assertRefused(share(this.sharer, JOB_READER, "user", this.other, "job", this.job, null), "UNAUTHORIZED");

        assignRow(sharing, "user", this.sharer, "job", this.job);
        assertStatus(share(this.sharer, JOB_READER, "user", this.other, "job", this.job, null), 201);
        EntityExchangeResult<String> refused = share(this.sharer, JOB_CONTRIBUTOR, "user", this.other, "job", this.job, null);
        assertRefused(refused, "SHARE_BEYOND_OWN_RIGHTS");
        assertThat(refused.getResponseBody()).contains("/job/edit", "/run/*").doesNotContain("/job/inspect");
    }

    @Test
    @DisplayName("on a catalog table through its layer, not on the layer through its table")
    void onACatalogTableThroughItsLayer() {
        holds(this.sharer, "catalog", this.layer, "/catalog/read", "/catalog/grant");

        EntityExchangeResult<String> given = share(this.sharer, CATALOG_READER, "user", this.other, "catalog", this.table, null);
        assertStatus(given, 201);
        assertRefused(share(this.sharer, CATALOG_CONTRIBUTOR, "user", this.other, "catalog", this.table, null),
                "SHARE_BEYOND_OWN_RIGHTS");
        assertThat(list(this.sharer, "catalog", this.table).getResponseBody()).contains(this.other);
        assertStatus(revoke(this.sharer, id(given)), 202);

        holds(this.other, "catalog", this.table, "/catalog/read", "/catalog/grant");
        assertRefused(share(this.other, CATALOG_READER, "user", this.owner, "catalog", this.layer, null), "UNAUTHORIZED");
    }

    // --- taking back and seeing -------------------------------------------------------------------

    @Test
    @DisplayName("removes an assignment of what they hold, not the owner's; sees them all")
    void removesWhatTheyHold() {
        holds(this.sharer, "bucket", this.bucket, "/bucket/read", "/bucket/grant");
        String owned = assignRow(BUCKET_OWNER, "user", this.owner, "bucket", this.bucket);
        String read = assignRow(BUCKET_READER, "user", this.other, "bucket", this.bucket);

        assertThat(list(this.sharer, "bucket", this.bucket).getResponseBody()).contains(owned, read);
        assertStatus(call(HttpMethod.GET, this.sharer, "/assignments/" + owned, null), 200);

        EntityExchangeResult<String> refused = revoke(this.sharer, owned);
        assertRefused(refused, "SHARE_BEYOND_OWN_RIGHTS");
        assertThat(refused.getResponseBody()).contains("/bucket/*");
        assertStatus(revoke(this.sharer, read), 202);
        assertThat(rows(this.owner)).isEqualTo(1);
        assertThat(rows(this.other)).isZero();
    }

    // --- time --------------------------------------------------------------------------------------

    @Test
    @DisplayName("what is given does not outlive what is held: later or no date refused, equal and earlier accepted")
    void doesNotOutliveWhatIsHeld() {
        Instant end = in(7);
        String sharing = role("/bucket/read", "/bucket/grant");
        FullContext.sql(assignment(sharing, "user", this.sharer, "bucket", this.bucket, end));

        EntityExchangeResult<String> forever = share(this.sharer, BUCKET_READER, "user", this.other, "bucket", this.bucket, null);
        assertRefused(forever, "SHARE_BEYOND_OWN_END");
        assertThat(forever.getResponseBody()).contains(end.toString());
        assertRefused(share(this.sharer, BUCKET_READER, "user", this.other, "bucket", this.bucket, end.plusSeconds(1)),
                "SHARE_BEYOND_OWN_END");
        // Nor to themselves, their own role included: granting it again would replace its date with none.
        assertRefused(share(this.sharer, sharing, "user", this.sharer, "bucket", this.bucket, null), "SHARE_BEYOND_OWN_END");
        assertRefused(share(this.sharer, BUCKET_READER, "group", this.group, "bucket", this.bucket, null), "SHARE_BEYOND_OWN_END");
        assertThat(rows(this.other)).isZero();

        assertStatus(share(this.sharer, BUCKET_READER, "user", this.other, "bucket", this.bucket, end), 201);
        assertStatus(share(this.sharer, BUCKET_READER, "user", this.other, "bucket", this.bucket, end.minusSeconds(60)), 201);
    }

    @Test
    @DisplayName("a permission held several times counts with its latest end, and one without end sets no limit")
    void theLatestEndCounts() {
        Instant sooner = in(2);
        Instant later = in(20);
        FullContext.sql(assignment(role("/bucket/read", "/bucket/grant"), "user", this.sharer, "bucket", this.bucket, sooner),
                assignment(role("/bucket/read", "/bucket/grant"), "group", this.group, "bucket", this.bucket, later));

        assertStatus(share(this.sharer, BUCKET_READER, "user", this.other, "bucket", this.bucket, later), 201);
        assertRefused(share(this.sharer, BUCKET_READER, "user", this.other, "bucket", this.bucket, later.plusSeconds(1)),
                "SHARE_BEYOND_OWN_END");

        holds(this.sharer, "bucket", this.bucket, "/bucket/read", "/bucket/grant");
        assertStatus(share(this.sharer, BUCKET_READER, "user", this.other, "bucket", this.bucket, null), 201);
    }

    @Test
    @DisplayName("a right to share that ends limits what is given, even of what is held for good")
    void theRightToShareEndsToo() {
        Instant end = in(3);
        holds(this.sharer, "bucket", this.bucket, "/bucket/read");
        FullContext.sql(assignment(role("/bucket/grant"), "user", this.sharer, "bucket", this.bucket, end));

        assertRefused(share(this.sharer, BUCKET_READER, "user", this.other, "bucket", this.bucket, null), "SHARE_BEYOND_OWN_END");
        assertStatus(share(this.sharer, BUCKET_READER, "user", this.other, "bucket", this.bucket, end), 201);
    }

    @Test
    @DisplayName("a right to share that ends still takes back what was given for good")
    void takesBackWhatHasNoEnd() {
        FullContext.sql(assignment(role("/bucket/read", "/bucket/grant"), "user", this.sharer, "bucket", this.bucket, in(3)));
        String forGood = assignRow(BUCKET_READER, "user", this.other, "bucket", this.bucket);

        assertStatus(revoke(this.sharer, forGood), 202);
        assertThat(rows(this.other)).isZero();
    }

    // --- another organisation ----------------------------------------------------------------------

    @Test
    @DisplayName("what a person or a group of the same id holds in another organisation does not count")
    void anotherOrganisationDoesNotCount() {
        holds(this.sharer, "bucket", this.bucket, "/bucket/read", "/bucket/grant");
        String more = role("/bucket/create", "/bucket/edit");
        String elsewhere = "sh-group2-" + this.run;
        FullContext.sql(
                // A member there of a group that holds more here.
                "insert into s_iam.group_member(tenant_id, group_id, user_id, created) values ('" + FullContext.TENANT_B + "', '"
                        + elsewhere + "', '" + this.sharer + "', now())",
                // More on the same bucket id, there.
                "insert into s_iam.role_assignment(id, tenant_id, role_id, principal_id, principal_type, resource_id, resource_type, "
                        + "created, updated) values ('sh-ra-b-" + this.run + "', '" + FullContext.TENANT_B + "', '" + more + "', '"
                        + this.sharer + "', 'user', '" + this.bucket + "', 'bucket', now(), now())");
        assignRow(more, "group", elsewhere, "bucket", this.bucket);
        assignRow(more, "user", this.sharer, "tenant", FullContext.TENANT_B);

        assertRefused(share(this.sharer, BUCKET_CONTRIBUTOR, "user", this.other, "bucket", this.bucket, null),
                "SHARE_BEYOND_OWN_RIGHTS");

        assignRow(more, "user", this.sharer, "bucket", this.bucket);
        assertStatus(share(this.sharer, BUCKET_CONTRIBUTOR, "user", this.other, "bucket", this.bucket, null), 201);
    }

    // --- unchanged ---------------------------------------------------------------------------------

    @Test
    @DisplayName("owners and the administrator give and remove as before, with no condition on the role or the date")
    void ownersAreUnchanged() {
        FullContext.sql(assignment(BUCKET_OWNER, "user", this.owner, "bucket", this.bucket, in(1)),
                assignment(PROJECT_OWNER, "user", this.owner, "project", PROJECT, in(1)));

        assertStatus(share(this.owner, BUCKET_OWNER, "user", this.other, "bucket", this.bucket, null), 201);
        EntityExchangeResult<String> beyond = share(this.owner, BUCKET_OWNER, "user", this.other, "project", PROJECT, null);
        assertStatus(beyond, 201);
        assertStatus(revoke(this.owner, id(beyond)), 202);
        EntityExchangeResult<String> reader = share(this.owner, PROJECT_READER, "user", this.other, "project", PROJECT, null);
        assertStatus(reader, 201);
        assertStatus(revoke(this.owner, id(reader)), 202);
        assertStatus(share(ADMIN, TENANT_ADMINISTRATOR, "user", this.other, "bucket", this.bucket, null), 201);
        assertStatus(share(ADMIN, role(), "user", this.other, "bucket", this.bucket, null), 201);
    }

    @Test
    @DisplayName("without a right to share: the same 403 as before, whatever the role and the resource")
    void withoutTheRightNothingIsSaid() {
        holds(this.sharer, "bucket", this.bucket, "/bucket/read");

        for (String role : new String[]{BUCKET_READER, "no-such-role"}) {
            for (String id : new String[]{this.bucket, "no-such-bucket"}) {
                EntityExchangeResult<String> refused = share(this.sharer, role, "user", this.other, "bucket", id, null);
                assertRefused(refused, "UNAUTHORIZED");
                assertThat(refused.getResponseBody()).contains("/bucket//grant on bucket " + id);
            }
        }
        assertThat(list(this.sharer, "bucket", this.bucket).getResponseBody()).doesNotContain(this.owner);
    }

    @Test
    @DisplayName("an identity that holds the right still does not assign")
    void applicationsAreUnchanged() {
        assignRow(role("/bucket/read", "/bucket/grant"), "client", "sh-client-" + this.run, "bucket", this.bucket);

        EntityExchangeResult<String> refused = this.client.post().uri("/api/v1/assignments").contentType(type("assignment"))
                .header("Authorization", "Bearer " + FullContext.clientToken(FullContext.REALM_A, "sh-client-" + this.run))
                .header("X-Tenant", TENANT)
                .bodyValue(body(BUCKET_READER, "user", this.other, "bucket", this.bucket, null))
                .exchange().expectBody(String.class).returnResult();

        assertThat(refused.getStatus().value()).as(refused.getResponseBody()).isEqualTo(403);
        assertThat(rows(this.other)).isZero();
    }

    // --- tooling -----------------------------------------------------------------------------------

    private static Instant in(long days) {
        return Instant.now().plus(days, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS).plusMillis(123);
    }

    private static String user(String id) {
        return "insert into s_iam.\"user\"(id, tenant_id, remote_user_id, username, password, email, locked, created, updated) values ('"
                + id + "', '" + TENANT + "', 'sub-" + id + "', '" + id + "', '***************', '" + id + "@graal.test', false, now(), now())";
    }

    private static String bucketRow(String id) {
        return "insert into s_system.bucket(id, tenant_id, name, scope, locked, created, updated, uri, labels, metadata) values ('"
                + id + "', '" + TENANT + "', '" + id + "', 'user', false, now(), now(), '{\"type\":\"generic\"}', '{}', '{}')";
    }

    /** A custom role of the organisation, written directly: these tests are about giving it. */
    private String role(String... permissions) {
        String id = "sh-role-" + this.run + "-" + UUID.randomUUID().toString().substring(0, 8);
        FullContext.sql("insert into s_iam.role(id, tenant_id, name, type, created, updated) values ('" + id + "', '" + TENANT
                + "', '" + id + "', 'custom', now(), now())");
        for (String permission : permissions) {
            FullContext.sql("insert into s_iam.permission(id, role_id, permission) values ('" + UUID.randomUUID() + "', '" + id
                    + "', '" + permission + "')");
        }
        return id;
    }

    private void holds(String user, String resourceType, String resourceId, String... permissions) {
        assignRow(role(permissions), "user", user, resourceType, resourceId);
    }

    private String assignRow(String role, String principalType, String principal, String resourceType, String resourceId) {
        String id = "sh-ra-" + this.run + "-" + UUID.randomUUID().toString().substring(0, 8);
        FullContext.sql("insert into s_iam.role_assignment(id, tenant_id, role_id, principal_id, principal_type, resource_id, "
                + "resource_type, created, updated) values ('" + id + "', '" + TENANT + "', '" + role + "', '" + principal + "', '"
                + principalType + "', '" + resourceId + "', '" + resourceType + "', now(), now())");
        return id;
    }

    private static String assignment(String role, String principalType, String principal, String resourceType,
                                     String resourceId, Instant expiresAt) {
        return "insert into s_iam.role_assignment(id, tenant_id, role_id, principal_id, principal_type, resource_id, resource_type, "
                + "created, updated, expires_at) values ('" + UUID.randomUUID() + "', '" + TENANT + "', '" + role + "', '" + principal
                + "', '" + principalType + "', '" + resourceId + "', '" + resourceType + "', now(), now(), '" + expiresAt + "')";
    }

    private static MediaType type(String resource) {
        return MediaType.parseMediaType("application/vnd.graal.systems.v1." + resource + "+json");
    }

    private static String body(String role, String principalType, String principal, String resourceType, String resourceId,
                               Instant expiresAt) {
        return "{\"role_id\":\"" + role + "\",\"principal_type\":\"" + principalType + "\",\"principal_id\":\"" + principal
                + "\",\"resource_type\":\"" + resourceType + "\",\"resource_id\":\"" + resourceId + "\""
                + (expiresAt == null ? "" : ",\"expires_at\":\"" + expiresAt + "\"") + "}";
    }

    private EntityExchangeResult<String> share(String who, String role, String principalType, String principal,
                                               String resourceType, String resourceId, Instant expiresAt) {
        return call(HttpMethod.POST, who, "/assignments", body(role, principalType, principal, resourceType, resourceId, expiresAt));
    }

    private EntityExchangeResult<String> revoke(String who, String assignmentId) {
        return call(HttpMethod.DELETE, who, "/assignments/" + assignmentId, null);
    }

    private EntityExchangeResult<String> list(String who, String resourceType, String resourceId) {
        return call(HttpMethod.GET, who, "/assignments?resource_type=" + resourceType + "&resource_id=" + resourceId, null);
    }

    private EntityExchangeResult<String> call(HttpMethod method, String who, String path, String body) {
        var spec = this.client.method(method).uri("/api/v1" + path).accept(MediaType.ALL)
                .header("Authorization", "Bearer " + FullContext.userToken(FullContext.REALM_A,
                        ADMIN.equals(who) ? ADMIN : "sub-" + who))
                .header("X-Tenant", TENANT);
        return (body == null ? spec : spec.contentType(type("assignment")).bodyValue(body))
                .exchange().expectBody(String.class).returnResult();
    }

    private static String id(EntityExchangeResult<String> created) {
        return created.getResponseBody().replaceFirst("(?s).*?\"id\":\"([^\"]+)\".*", "$1");
    }

    private static void assertStatus(EntityExchangeResult<String> response, int status) {
        assertThat(response.getStatus().value()).as(response.getResponseBody()).isEqualTo(status);
    }

    private static void assertRefused(EntityExchangeResult<String> response, String code) {
        assertStatus(response, 403);
        assertThat(response.getResponseBody()).contains("\"" + code + "\"");
    }

    private static int rows(String principalId) {
        return Integer.parseInt(FullContext.queryString("select count(*)::text from s_iam.role_assignment where tenant_id = '"
                + TENANT + "' and principal_id = '" + principalId + "'"));
    }
}
