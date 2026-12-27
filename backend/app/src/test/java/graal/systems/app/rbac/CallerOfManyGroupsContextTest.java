// SPDX-License-Identifier: Apache-2.0
package graal.systems.app.rbac;

import graal.systems.app.context.FullContext;
import graal.systems.app.context.FullContextTest;
import graal.systems.core.Tenant;
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.GrantedResources;
import graal.systems.security.rbac.RbacService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.EntityExchangeResult;
import org.springframework.transaction.ReactiveTransactionManager;
import org.springframework.transaction.reactive.TransactionalOperator;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A person who belongs to many groups, as a directory gives them, checked inside a transaction: one connection for
 * everything. Behind an open list of groups, the first check never came back: 33 groups were enough.
 */
class CallerOfManyGroupsContextTest extends FullContextTest {

    private static final String TENANT = FullContext.TENANT_A;
    private static final int GROUPS = 300;
    private static final int JOBS = 50;

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
        clean();
        FullContext.sql(
                "insert into s_iam.\"user\"(id, tenant_id, remote_user_id, username, password, email, locked, created, updated) values "
                        + "('mg-user', '" + TENANT + "', 'sub-mg-user', 'mg-user', '***************', 'mg@graal.test', false, now(), now())",
                "insert into s_iam.\"group\"(id, tenant_id, name, created, updated, locked) "
                        + "select 'mg-group-' || i, '" + TENANT + "', 'mg-group-' || i, now(), now(), false from generate_series(1, " + GROUPS + ") i",
                "insert into s_iam.group_member(tenant_id, group_id, user_id, created) "
                        + "select '" + TENANT + "', 'mg-group-' || i, 'mg-user', now() from generate_series(1, " + GROUPS + ") i",
                // Project Owner, through one of these groups only.
                "insert into s_iam.role_assignment(id, tenant_id, role_id, principal_id, principal_type, resource_id, resource_type, created, updated) values "
                        + "('mg-ra', '" + TENANT + "', '0000-0000-0000-0004', 'mg-group-" + GROUPS + "', 'group', 'c7-project-a', 'project', now(), now())",
                "insert into s_system.job(id, identity_id, scope, tenant_id, project_id, created, description, max_retries, metadata, labels, "
                        + "name, notifications, libraries, secrets, options, parameters, schedule, timeout_seconds, updated, owner, is_continuous) values "
                        + "('mg-job', '" + FullContext.IDENTITY_A + "', 'user', '" + TENANT + "', 'c7-project-a', now(), 'j', 0, '{}', '{}', "
                        + "'mg-job', '{}', '[]', '[]', '{\"type\":\"bash\"}', '[]', null, 0, now(), 'c7-user-a', false)",
                "insert into s_system.job(id, identity_id, scope, tenant_id, project_id, created, description, max_retries, metadata, labels, "
                        + "name, notifications, libraries, secrets, options, parameters, schedule, timeout_seconds, updated, owner, is_continuous) "
                        + "select 'mg-job-' || i, identity_id, scope, tenant_id, project_id, created, description, max_retries, metadata, labels, "
                        + "'mg-job-' || i, notifications, libraries, secrets, options, parameters, schedule, timeout_seconds, updated, owner, is_continuous "
                        + "from s_system.job, generate_series(2, " + JOBS + ") i where id = 'mg-job'");
    }

    @AfterEach
    void clean() {
        FullContext.sql("delete from s_system.job where id like 'mg-job%'",
                "delete from s_iam.role_assignment where id = 'mg-ra'",
                "delete from s_iam.group_member where user_id = 'mg-user'",
                "delete from s_iam.\"group\" where id like 'mg-group-%'",
                "delete from s_iam.\"user\" where id = 'mg-user'");
    }

    @Test
    @Timeout(300)
    @DisplayName("a list of 50 jobs answers a person of 300 groups in a normal time, with what one group gives")
    void theListOfJobsAnswers() {
        long start = System.nanoTime();
        EntityExchangeResult<String> jobs = this.client.mutate().responseTimeout(Duration.ofSeconds(280)).build()
                .get().uri("/api/v1/jobs?size=" + JOBS).accept(MediaType.ALL)
                .header("X-Tenant", TENANT)
                .header("Authorization", "Bearer " + FullContext.userToken(FullContext.REALM_A, "sub-mg-user"))
                .exchange().expectBody(String.class).returnResult();
        assertThat(jobs.getStatus().value()).as(jobs.getResponseBody()).isEqualTo(200);
        Duration took = Duration.ofNanos(System.nanoTime() - start);
        assertThat(jobs.getResponseBody()).contains("\"mg-job\"", "\"mg-job-" + JOBS + "\"");
        // Generous for a loaded machine: one statement per group and per check takes far longer.
        assertThat(took).isLessThan(Duration.ofSeconds(15));
    }

    @Test
    @Timeout(60)
    @DisplayName("what these groups give together is told inside a transaction too")
    void grantedResourcesInsideATransaction() {
        Tenant tenant = new Tenant();
        tenant.setId(TENANT);
        TransactionalOperator transaction = TransactionalOperator.create(this.context.getBean(ReactiveTransactionManager.class));
        GrantedResources granted = transaction.transactional(this.context.getBean(RbacService.class)
                        .grantedResources(tenant, CommonActions.PROJECT, CommonActions.PROJECT_READ, "user", "mg-user"))
                .block(Duration.ofSeconds(40));
        assertThat(granted).isEqualTo(new GrantedResources(false, java.util.Set.of("c7-project-a")));
    }

    @Test
    @Timeout(60)
    @DisplayName("their list can be followed by a query for each of them inside a transaction")
    void aQueryForEachGroupInsideATransaction() {
        Tenant tenant = new Tenant();
        tenant.setId(TENANT);
        RbacService rbac = this.context.getBean(RbacService.class);
        TransactionalOperator transaction = TransactionalOperator.create(this.context.getBean(ReactiveTransactionManager.class));
        Long owners = transaction.transactional(rbac.groupsOfUser(tenant, "mg-user")
                        .concatMap(group -> rbac.effectivePermissions(tenant, "group", group, CommonActions.PROJECT, "c7-project-a").collectList())
                        .filter(permissions -> !permissions.isEmpty()))
                .count().block(Duration.ofSeconds(40));
        assertThat(owners).isEqualTo(1);
    }
}
