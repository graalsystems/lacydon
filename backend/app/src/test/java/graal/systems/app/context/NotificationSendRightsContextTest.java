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
 * {@code POST /notifications} writes in somebody's console: {@code /tenant/admin}, and a recipient of the same tenant.
 * The platform's own senders are not concerned.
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
        FullContext.sql("insert into s_iam.role_assignment(id, tenant_id, role_id, principal_id, principal_type, resource_id, "
                + "resource_type, created, updated) values ('ra-nt-admin', '" + TENANT_A + "', '0000-0000-0000-0001', 'nt-admin', "
                + "'user', '" + TENANT_A + "', 'tenant', now(), now()) on conflict do nothing");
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
        return this.client.post().uri("/api/v1/notifications")
                .header("X-Tenant", TENANT_A)
                .header("Authorization", "Bearer " + FullContext.userToken("nt-realm-a", "sub-" + as))
                .contentType(NOTIFICATION)
                .bodyValue("{\"to\":\"" + to + "\",\"subject\":\"" + subject + "\",\"body\":\"b\"}")
                .exchange().expectBody(String.class).returnResult();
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
    }
}
