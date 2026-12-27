// SPDX-License-Identifier: Apache-2.0
package graal.systems.iam.domain;

import graal.systems.app.context.FullContext;
import graal.systems.app.context.FullContextTest;
import graal.systems.core.AuthenticationType;
import graal.systems.core.InternalAuthentication;
import graal.systems.core.Tenant;
import graal.systems.core.User;
import graal.systems.iam.adapter.RoleRepositoryAdapter;
import graal.systems.security.rbac.AbstractRbacService;
import graal.systems.security.rbac.RbacService;
import graal.systems.security.rbac.ResourceGrant;
import graal.systems.security.rbac.Scope;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The groups of a person are read in one statement. What it decides is compared with what the default methods of
 * {@link AbstractRbacService} decide group by group, on the same rows.
 */
class GroupRightsInOneReadContextTest extends FullContextTest {

    private static final String TENANT = FullContext.TENANT_A;
    private static final String OTHER = FullContext.TENANT_B;
    private static final int GROUPS = 8;

    private static final List<String> ROLES = List.of("0000-0000-0000-0001", "0000-0000-0000-0003",
            "0000-0000-0000-0004", "0000-0000-0000-0005", "0000-0000-0000-0007", "0000-0000-0000-0008",
            "eq-role-project-all", "eq-role-grant", "eq-role-empty");
    /** resource type, resource id */
    private static final List<String[]> RESOURCES = List.of(new String[]{"project", "eq-p1"},
            new String[]{"project", "eq-p2"}, new String[]{"project", "eq-p3"}, new String[]{"job", "eq-j1"},
            new String[]{"tenant", TENANT}, new String[]{"tenant", OTHER});
    private static final List<String> PERMISSIONS = List.of("/project/read", "/project/grant", "/project/edit",
            "/job/read", "/run/create", "/user/read", "/tenant/admin");
    private static final List<String> RANDOM_PEOPLE = List.of("eq-r1", "eq-r2", "eq-r3", "eq-r4", "eq-r5");
    private static final List<String> PEOPLE = List.of("eq-lead", "eq-expired", "eq-wide", "eq-wide-reader",
            "eq-contributor", "eq-nothing", "eq-elsewhere", "eq-r1", "eq-r2", "eq-r3", "eq-r4", "eq-r5");

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
        clean();
        List<String> sql = new ArrayList<>();
        sql.add("insert into s_iam.role(id, type, name, description, created, updated, metadata) values "
                + "('eq-role-project-all', 'eq', 'eq all', '', now(), now(), '{}'), "
                + "('eq-role-grant', 'eq', 'eq grant', '', now(), now(), '{}'), "
                + "('eq-role-empty', 'eq', 'eq empty', '', now(), now(), '{}')");
        sql.add("insert into s_iam.permission(id, role_id, permission) values "
                + "('eq-perm-1', 'eq-role-project-all', '/project/*'), "
                + "('eq-perm-2', 'eq-role-grant', '/project/grant')");
        PEOPLE.forEach(user -> sql.add("insert into s_iam.\"user\"(id, tenant_id, remote_user_id, username, password, email, "
                + "locked, created, updated) values ('" + user + "', '" + TENANT + "', 'sub-" + user + "', '" + user
                + "', '***************', '" + user + "@graal.test', false, now(), now())"));

        member(sql, TENANT, "eq-g-lead", "eq-lead");
        member(sql, TENANT, "eq-g-plain", "eq-lead");
        assign(sql, TENANT, "eq-role-grant", "group", "eq-g-lead", "project", "eq-p1", null);
        assign(sql, TENANT, "0000-0000-0000-0007", "user", "eq-lead", "project", "eq-p2", null);

        member(sql, TENANT, "eq-g-expired", "eq-expired");
        assign(sql, TENANT, "0000-0000-0000-0004", "group", "eq-g-expired", "project", "eq-p1", "-1 hour");
        assign(sql, TENANT, "0000-0000-0000-0001", "group", "eq-g-expired", "tenant", TENANT, "-1 hour");

        member(sql, TENANT, "eq-g-wide", "eq-wide");
        member(sql, TENANT, "eq-g-wide", "eq-wide-reader");
        assign(sql, TENANT, "eq-role-project-all", "group", "eq-g-wide", "tenant", TENANT, "1 day");
        member(sql, TENANT, "eq-g-reader", "eq-wide-reader");
        assign(sql, TENANT, "0000-0000-0000-0007", "group", "eq-g-reader", "project", "eq-p3", null);

        member(sql, TENANT, "eq-g-contributor", "eq-contributor");
        assign(sql, TENANT, "0000-0000-0000-0005", "group", "eq-g-contributor", "project", "eq-p1", null);

        // A group of the same id in the other tenant, with its members and its rights; and rows of the other
        // tenant that name this tenant's people and resources.
        member(sql, OTHER, "eq-g-lead", "eq-elsewhere");
        assign(sql, TENANT, "0000-0000-0000-0005", "user", "eq-elsewhere", "job", "eq-j1", null);
        assign(sql, OTHER, "0000-0000-0000-0001", "group", "eq-g-lead", "tenant", OTHER, null);
        assign(sql, OTHER, "0000-0000-0000-0001", "group", "eq-g-contributor", "tenant", TENANT, null);
        assign(sql, OTHER, "eq-role-grant", "group", "eq-g-contributor", "project", "eq-p1", null);
        // A tenant row of this tenant that names the other one gives nothing.
        assign(sql, TENANT, "0000-0000-0000-0001", "group", "eq-g-contributor", "tenant", OTHER, null);

        Random random = new Random(42);
        for (String user : RANDOM_PEOPLE) {
            for (int group = 1; group <= GROUPS; group++) {
                if (random.nextBoolean()) {
                    member(sql, random.nextInt(5) == 0 ? OTHER : TENANT, "eq-g-" + group, user);
                }
            }
        }
        for (int i = 0; i < 70; i++) {
            boolean group = random.nextInt(4) != 0;
            String[] resource = RESOURCES.get(random.nextInt(RESOURCES.size()));
            // Few rights on the whole tenant, or everybody ends up with everything.
            if ("tenant".equals(resource[0]) && random.nextInt(3) != 0) {
                resource = RESOURCES.get(random.nextInt(4));
            }
            assign(sql, random.nextInt(6) == 0 ? OTHER : TENANT, ROLES.get(random.nextInt(ROLES.size())),
                    group ? "group" : "user",
                    group ? "eq-g-" + (1 + random.nextInt(GROUPS)) : RANDOM_PEOPLE.get(random.nextInt(RANDOM_PEOPLE.size())),
                    resource[0], resource[1], new String[]{null, null, "-1 minute", "1 day"}[random.nextInt(4)]);
        }
        FullContext.sql(sql.toArray(String[]::new));
    }

    @AfterEach
    void clean() {
        FullContext.sql("delete from s_iam.role_assignment where id like 'eq-%'",
                "delete from s_iam.group_member where user_id like 'eq-%'",
                "delete from s_iam.permission where id like 'eq-%'",
                "delete from s_iam.role where id like 'eq-%'",
                "delete from s_iam.\"user\" where id like 'eq-%'");
    }

    @Test
    @DisplayName("one statement for all the groups decides as one statement for each group")
    void sameDecisions() {
        RbacService inOneRead = this.context.getBean(RbacService.class);
        RbacService groupByGroup = groupByGroup(this.context.getBean(RoleRepositoryAdapter.class));
        Tenant tenant = tenant(TENANT);
        int granted = 0;
        int denied = 0;

        for (String user : PEOPLE) {
            for (String[] resource : RESOURCES) {
                List<String> held = inOneRead.effectivePermissions(tenant, "user", user, resource[0], resource[1])
                        .collectList().block();
                assertThat(held).as("%s on %s %s", user, resource[0], resource[1]).containsExactlyInAnyOrderElementsOf(
                        groupByGroup.effectivePermissions(tenant, "user", user, resource[0], resource[1])
                                .collectList().block());
                for (String permission : PERMISSIONS) {
                    Scope scope = Scope.of(resource[0], resource[1], permission);
                    boolean decision = as(user, inOneRead.hasPermission(tenant, scope)).block();
                    assertThat(decision).as("%s %s on %s %s", user, permission, resource[0], resource[1])
                            .isEqualTo(as(user, groupByGroup.hasPermission(tenant, scope)).block());
                    if (decision) {
                        granted++;
                    } else {
                        denied++;
                    }
                }
            }
            for (String type : List.of("project", "job", "tenant")) {
                for (String permission : PERMISSIONS) {
                    assertThat(inOneRead.grantedResources(tenant, type, permission, "user", user).block())
                            .as("%s %s on every %s", user, permission, type)
                            .isEqualTo(groupByGroup.grantedResources(tenant, type, permission, "user", user).block());
                }
            }
        }
        // The rows give both answers, often enough for the comparison to mean something.
        assertThat(granted).isGreaterThan(50);
        assertThat(denied).isGreaterThan(50);

        assertThat(as("eq-lead", inOneRead.hasPermission(tenant, "project", "eq-p1", "/project/grant")).block()).isTrue();
        assertThat(as("eq-expired", inOneRead.hasPermission(tenant, "project", "eq-p1", "/project/read")).block()).isFalse();
        assertThat(as("eq-elsewhere", inOneRead.hasPermission(tenant, "project", "eq-p1", "/project/grant")).block()).isFalse();
    }

    @Test
    @DisplayName("who leads a project: a right on a project, or on the tenant with a role on some project")
    void whoLeadsAProject() {
        DirectoryReaders readers = this.context.getBean(DirectoryReaders.class);
        Tenant tenant = tenant(TENANT);
        assertThat(as("eq-lead", readers.leadsAProject(tenant)).block()).as("through a group").isTrue();
        assertThat(as("eq-wide-reader", readers.leadsAProject(tenant)).block()).as("tenant-wide, reads a project").isTrue();
        assertThat(as("eq-wide", readers.leadsAProject(tenant)).block()).as("tenant-wide, on no project").isFalse();
        assertThat(as("eq-contributor", readers.leadsAProject(tenant)).block()).as("may not grant").isFalse();
        assertThat(as("eq-expired", readers.leadsAProject(tenant)).block()).as("ended").isFalse();
        assertThat(as("eq-nothing", readers.leadsAProject(tenant)).block()).as("no role").isFalse();
        assertThat(as("eq-elsewhere", readers.leadsAProject(tenant)).block()).as("other tenant's group").isFalse();
    }

    /** The reads of {@code LocalRbacServiceImpl}, one principal at a time: the defaults handle the groups. */
    private static RbacService groupByGroup(RoleRepositoryAdapter roles) {
        return new AbstractRbacService() {
            @Override
            protected Flux<String> groupsOf(Tenant tenant, String userId) {
                return roles.findGroupIdsForUser(tenant, userId);
            }

            @Override
            protected Flux<String> assignedPermissions(Tenant tenant, String principalType, String principalId,
                                                       String resourceType, String resourceId) {
                return roles.findPermissionsForPrincipalAndResource(tenant, principalType, principalId, resourceType, resourceId);
            }

            @Override
            protected Flux<ResourceGrant> grantsOf(Tenant tenant, String principalType, String principalId,
                                                   String resourceType) {
                return roles.findGrantsForPrincipal(tenant, principalType, principalId, resourceType);
            }

            @Override
            public Mono<Boolean> hasPermission(Tenant tenant, Scope scope, String principalType, String principalId) {
                return assignedPermissions(tenant, principalType, principalId, scope.getType(), scope.getId())
                        .collectList()
                        .map(permissions -> checkPermissions(scope.getPermission(), permissions));
            }

            @Override
            public Mono<Void> assign(Tenant tenant, String roleId, String principalType, String principalId,
                                     String resourceType, String resourceId) {
                return Mono.error(new UnsupportedOperationException());
            }
        };
    }

    private static void member(List<String> sql, String tenant, String group, String user) {
        sql.add("insert into s_iam.group_member(tenant_id, group_id, user_id, created) values ('" + tenant + "', '"
                + group + "', '" + user + "', now()) on conflict do nothing");
    }

    private static void assign(List<String> sql, String tenant, String role, String principalType, String principal,
                               String resourceType, String resourceId, String ends) {
        sql.add("insert into s_iam.role_assignment(id, tenant_id, role_id, principal_id, principal_type, resource_id, "
                + "resource_type, created, updated, expires_at) values ('eq-ra-" + sql.size() + "', '" + tenant + "', '"
                + role + "', '" + principal + "', '" + principalType + "', '" + resourceId + "', '" + resourceType
                + "', now(), now(), " + (ends == null ? "null" : "now() + interval '" + ends + "'")
                + ") on conflict do nothing");
    }

    private static <T> Mono<T> as(String userId, Mono<T> mono) {
        User user = new User();
        user.setId(userId);
        return mono.contextWrite(ReactiveSecurityContextHolder.withAuthentication(
                new InternalAuthentication(TENANT, AuthenticationType.USER, user, userId, List.of(), false, null)));
    }

    private static Tenant tenant(String id) {
        Tenant tenant = new Tenant();
        tenant.setId(id);
        return tenant;
    }
}
