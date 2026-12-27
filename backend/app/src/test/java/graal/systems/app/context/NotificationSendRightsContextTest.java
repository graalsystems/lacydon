package graal.systems.app.context;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.system.JobRun;
import graal.systems.system.Job;
import graal.systems.system.adapter.NotificationRepositoryAdapter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.EntityExchangeResult;

import java.time.Duration;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code POST /notifications} writes in somebody's console: {@code /tenant/admin} to a person of the same tenant, and
 * whoever changes or runs something in a project to the people who read it. The platform's own senders are not
 * concerned.
 */
class NotificationSendRightsContextTest extends FullContextTest {

    static final String TENANT_A = "nt-tenant-a";
    static final String TENANT_B = "nt-tenant-b";
    static final MediaType NOTIFICATION = MediaType.parseMediaType("application/vnd.graal.systems.v1.notification+json");

    @BeforeEach
    void seed() {
        tenant(TENANT_A, "nt-realm-a");
        tenant(TENANT_B, "nt-realm-b");
        user("nt-admin", TENANT_A);
        user("nt-member", TENANT_A);
        user("nt-person", TENANT_A);
        user("nt-stranger", TENANT_B);
        assignment("nt-admin", "0000-0000-0000-0001", "user", "tenant", TENANT_A);

        project("nt-project");
        project("nt-elsewhere");
        for (String id : new String[]{"nt-owner", "nt-reader", "nt-grouped"}) {
            user(id, TENANT_A);
        }
        assignment("nt-owner", "0000-0000-0000-0004", "user", "project", "nt-project");
        assignment("nt-reader", "0000-0000-0000-0007", "user", "project", "nt-project");
        assignment("nt-readers", "0000-0000-0000-0007", "group", "project", "nt-project");
        assignment("nt-agent", "0000-0000-0000-0004", "client", "project", "nt-project");
        assignment("nt-named", "0000-0000-0000-0004", "client", "project", "nt-project");
        FullContext.sql("insert into s_iam.identity(id, tenant_id, type, name, description, secret, created, updated, labels, metadata, locked) values "
                + "('nt-named', '" + TENANT_A + "', 'internal', 'night import', 'test', 'test-secret', now(), now(), '{}', '{}', false) "
                + "on conflict do nothing");
        // an assignment that outlived its account
        assignment("nt-gone", "0000-0000-0000-0007", "user", "project", "nt-project");
        FullContext.sql(
                "insert into s_iam.\"group\"(id, tenant_id, name, created, updated, locked) values "
                        + "('nt-readers', '" + TENANT_A + "', 'nt-readers', now(), now(), false) on conflict do nothing",
                "insert into s_iam.group_member(tenant_id, group_id, user_id, created) values "
                        + "('" + TENANT_A + "', 'nt-readers', 'nt-grouped', now()) on conflict do nothing");
    }

    private static void project(String id) {
        FullContext.sql("insert into s_system.project(id, tenant_id, name, description, scope, created, updated, locked, favorite, badge, owner) values "
                + "('" + id + "', '" + TENANT_A + "', '" + id + "', 'p', 'private', now(), now(), false, false, '', 'nt-owner') on conflict do nothing");
    }

    private static void assignment(String principal, String role, String principalType, String type, String resource) {
        FullContext.sql("insert into s_iam.role_assignment(id, tenant_id, role_id, principal_id, principal_type, resource_id, "
                + "resource_type, created, updated) values ('ra-" + principal + "', '" + TENANT_A + "', '" + role + "', '" + principal
                + "', '" + principalType + "', '" + resource + "', '" + type + "', now(), now()) on conflict do nothing");
    }

    private static void tenant(String id, String realm) {
        FullContext.sql(
                "insert into s_tenant.tenant(id, type, name, realm, sku, email, description, metadata, created, updated) values "
                        + "('" + id + "', 'standard', '" + id + "', '" + realm + "', 'free', '" + id + "@graal.test', 'N', '{}', now(), now()) "
                        + "on conflict do nothing");
    }

    private static void user(String id, String tenant) {
        FullContext.sql("insert into s_iam.\"user\"(id, tenant_id, remote_user_id, username, password, email, locked, created, updated) "
                + "values ('" + id + "', '" + tenant + "', 'sub-" + id + "', '" + id + "', '***************', '" + id
                + "@graal.test', false, now(), now()) on conflict do nothing");
    }

    private EntityExchangeResult<String> send(String as, String to, String subject) {
        return post(FullContext.userToken("nt-realm-a", "sub-" + as),
                "{\"to\":\"" + to + "\",\"subject\":\"" + subject + "\",\"body\":\"b\"}");
    }

    private EntityExchangeResult<String> sendAbout(String project, String token, String to, String subject) {
        return post(token, "{\"to\":\"" + to + "\",\"subject\":\"" + subject + "\",\"body\":\"b\","
                + "\"vars\":{\"project_id\":\"" + project + "\"}}");
    }

    private EntityExchangeResult<String> post(String token, String body) {
        return this.client.post().uri("/api/v1/notifications")
                .header("X-Tenant", TENANT_A)
                .header("Authorization", "Bearer " + token)
                .contentType(NOTIFICATION)
                .bodyValue(body)
                .exchange().expectBody(String.class).returnResult();
    }

    private static String as(String user) {
        return FullContext.userToken("nt-realm-a", "sub-" + user);
    }

    private static String senders(String recipient, String subject) {
        return FullContext.queryString("select string_agg(coalesce(sender || '=' || sender_name, 'platform'), ',' order by seq) "
                + "from s_notification.notification where recipient = '" + recipient + "' and payload like '%" + subject + "%'");
    }

    private static long stored(String recipient, String subject) {
        return Long.parseLong(FullContext.queryString("select count(*) from s_notification.notification where recipient = '" + recipient
                + "' and payload like '%" + subject + "%'"));
    }

    @Test
    @DisplayName("a member sends nothing to anybody")
    void memberIsRefused() {
        String subject = "member-" + UUID.randomUUID();
        assertThat(send("nt-member", "nt-person", subject).getStatus().value()).isEqualTo(403);
        assertThat(send("nt-member", "nt-stranger", subject).getStatus().value()).isEqualTo(403);
        assertThat(stored("nt-person", subject) + stored("nt-stranger", subject)).isZero();
    }

    @Test
    @DisplayName("the Tenant Administrator writes to a person of the tenant, to nobody else, with one answer")
    void administratorWritesInsideTheTenantOnly() {
        String subject = "admin-" + UUID.randomUUID();
        assertThat(send("nt-admin", "nt-person", subject).getStatus().value()).isEqualTo(201);
        assertThat(stored("nt-person", subject)).isOne();

        EntityExchangeResult<String> elsewhere = send("nt-admin", "nt-stranger", subject);
        EntityExchangeResult<String> unknown = send("nt-admin", "nt-nobody", subject);
        assertThat(elsewhere.getStatus().value()).isEqualTo(400);
        assertThat(unknown.getStatus().value()).isEqualTo(400);
        assertThat(elsewhere.getResponseBody()).contains("RECIPIENT_NOT_FOUND")
                .isEqualTo(unknown.getResponseBody().replace("nt-nobody", "nt-stranger"));
        assertThat(stored("nt-stranger", subject) + stored("nt-nobody", subject)).isZero();
    }

    @Test
    @DisplayName("whoever writes in a project tells the people who read it, a person or an agent's application")
    void writerOfAProjectTellsItsReaders() {
        String subject = "project-" + UUID.randomUUID();
        for (String to : new String[]{"nt-reader", "nt-grouped", "nt-owner", "nt-admin"}) {
            assertThat(sendAbout("nt-project", as("nt-owner"), to, subject).getStatus().value()).as(to).isEqualTo(201);
            assertThat(stored(to, subject)).as(to).isOne();
        }
        String agent = FullContext.clientToken("nt-realm-a", "nt-agent");
        assertThat(sendAbout("nt-project", agent, "nt-reader", subject).getStatus().value()).isEqualTo(201);
        assertThat(stored("nt-reader", subject)).isEqualTo(2);
    }

    @Test
    @DisplayName("the person who reads it is told which account sent it, whatever the caller writes there")
    void theSenderIsTheCaller() {
        String subject = "signed-" + UUID.randomUUID();
        assertThat(post(as("nt-owner"), "{\"to\":\"nt-reader\",\"subject\":\"" + subject + "\",\"body\":\"b\","
                + "\"sender\":{\"type\":\"user\",\"id\":\"nt-admin\",\"name\":\"nt-admin\"},"
                + "\"vars\":{\"project_id\":\"nt-project\"}}").getStatus().value()).isEqualTo(201);
        assertThat(sendAbout("nt-project", FullContext.clientToken("nt-realm-a", "nt-agent"), "nt-reader", subject)
                .getStatus().value()).isEqualTo(201);
        assertThat(sendAbout("nt-project", FullContext.clientToken("nt-realm-a", "nt-named"), "nt-reader", subject)
                .getStatus().value()).isEqualTo(201);
        assertThat(senders("nt-reader", subject))
                .isEqualTo("user:nt-owner=nt-owner,client:nt-agent=nt-agent,client:nt-named=night import");

        String read = this.client.get().uri("/api/v1/notifications?size=100")
                .header("X-Tenant", TENANT_A).header("Authorization", "Bearer " + as("nt-reader"))
                .exchange().expectStatus().isOk().expectBody(String.class).returnResult().getResponseBody();
        assertThat(read).contains(subject).contains("\"sender\":{\"type\":\"user\",\"id\":\"nt-owner\",\"name\":\"nt-owner\"}")
                .doesNotContain("\"id\":\"nt-admin\"");
    }

    @Test
    @DisplayName("nobody else is told: one answer for who does not read the project and for who does not exist")
    void writerOfAProjectTellsNobodyElse() {
        String subject = "outside-" + UUID.randomUUID();
        String expected = null;
        for (String to : new String[]{"nt-person", "nt-stranger", "nt-nobody", "nt-gone"}) {
            EntityExchangeResult<String> response = sendAbout("nt-project", as("nt-owner"), to, subject);
            assertThat(response.getStatus().value()).as(to).isEqualTo(400);
            String answer = response.getResponseBody().replace(to, "?");
            expected = expected == null ? answer : expected;
            assertThat(answer).as(to).contains("RECIPIENT_NOT_IN_PROJECT").isEqualTo(expected);
            assertThat(stored(to, subject)).as(to).isZero();
        }
    }

    @Test
    @DisplayName("the project is one the caller writes in: not another one, not one they only read, not none")
    void theProjectIsTheCallers() {
        String subject = "refused-" + UUID.randomUUID();
        assertThat(sendAbout("nt-elsewhere", as("nt-owner"), "nt-admin", subject).getStatus().value()).isEqualTo(403);
        assertThat(sendAbout("nt-project", as("nt-reader"), "nt-owner", subject).getStatus().value()).isEqualTo(403);
        assertThat(sendAbout("nt-project", as("nt-member"), "nt-owner", subject).getStatus().value()).isEqualTo(403);
        assertThat(sendAbout("", as("nt-owner"), "nt-reader", subject).getStatus().value()).isEqualTo(403);
        assertThat(send("nt-owner", "nt-reader", subject).getStatus().value()).isEqualTo(403);
        assertThat(post(as("nt-owner"), "").getStatus().value()).isEqualTo(403);
        assertThat(stored("nt-admin", subject) + stored("nt-owner", subject) + stored("nt-reader", subject)).isZero();
    }

    @Test
    @DisplayName("a run notification, sent by the platform itself, still arrives")
    void platformSendersAreNotConcerned() {
        Tenant tenant = new Tenant();
        tenant.setId(TENANT_A);
        Job job = new Job();
        job.setName("nt-job-" + UUID.randomUUID());
        JobRun run = new JobRun();
        run.setId("nt-run");
        this.context.getBean("systemNotificationRepositoryBridge", NotificationRepositoryAdapter.class)
                .startedJobRun(tenant, "nt-person", job, run)
                .block(Duration.ofSeconds(20));
        assertThat(stored("nt-person", job.getName())).isOne();
        assertThat(senders("nt-person", job.getName())).isEqualTo("platform");
    }
}
