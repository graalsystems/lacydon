// SPDX-License-Identifier: Apache-2.0
package graal.systems.iam.domain;

import graal.systems.core.Application;
import graal.systems.core.Group;
import graal.systems.core.Identity;
import graal.systems.core.Role;
import graal.systems.core.RoleAndAssignment;
import graal.systems.core.RoleAssignment;
import graal.systems.core.Tenant;
import graal.systems.core.User;
import graal.systems.iam.adapter.LocalApplicationRepositoryAdapter;
import graal.systems.iam.adapter.LocalGroupRepositoryAdapter;
import graal.systems.iam.adapter.LocalIdentityRepositoryAdapter;
import graal.systems.iam.adapter.LocalUserRepositoryAdapter;
import graal.systems.iam.adapter.RoleRepositoryAdapter;
import graal.systems.security.rbac.RbacService;
import graal.systems.core.date.DefaultInstantFactory;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * GET /assignments enriches each assignment with its principal INSIDE a transaction, hence on a
 * single R2DBC connection. An unbounded flatMap stacked one query per assignment there and overflowed
 * the connection's queue ("request queue limit is exceeded", 500, measured on 2026-10-01); one query
 * after the other then took a minute on thousands of assignments. The principals are read by sets of
 * ids: one statement per kind and per slice, never two in flight.
 */
class RoleManagerAssignmentsConcurrencyTest {

    private final Tenant tenant = new Tenant();
    private final RoleRepositoryAdapter roles = mock(RoleRepositoryAdapter.class);
    private final LocalUserRepositoryAdapter users = mock(LocalUserRepositoryAdapter.class);
    private final LocalGroupRepositoryAdapter groups = mock(LocalGroupRepositoryAdapter.class);
    private final LocalIdentityRepositoryAdapter identities = mock(LocalIdentityRepositoryAdapter.class);
    private final LocalApplicationRepositoryAdapter applications = mock(LocalApplicationRepositoryAdapter.class);

    private final AtomicInteger inFlight = new AtomicInteger();
    private final AtomicInteger max = new AtomicInteger();
    /** One entry per statement, in the order they went out: {@code kind:number of ids}. */
    private final List<String> statements = new ArrayList<>();

    @Test
    @DisplayName("500 assignments of 500 users: ONE read of users, and all returned in order")
    void usersAreReadInOneStatement() {
        assignments(500, i -> new String[]{"user", "u-" + i});
        // the read by one id stays answered: the test fails on the count, not on an unstubbed mock
        when(this.users.findUserById(any(), anyString())).thenAnswer(call -> {
            this.statements.add("user by id");
            return Mono.just(user(call.getArgument(1)));
        });
        when(this.users.findUsersByIds(any(), anyList())).thenAnswer(call -> read("users", call.getArgument(1), RoleManagerAssignmentsConcurrencyTest::user));

        expectInOrder(500);

        assertThat(this.statements).containsExactly("users:500");
        assertThat(this.max.get()).as("simultaneous principal reads on the connection").isEqualTo(1);
    }

    @Test
    @DisplayName("every kind past one slice: one statement per kind and per 500 ids, never two in flight")
    void slicesAreReadOneAfterTheOther() {
        // 1100 users, 600 groups, 700 identities (half of them named as clients), 600 applications
        assignments(3000, i -> i < 1100 ? new String[]{"user", "u-" + i}
                : i < 1700 ? new String[]{"group", "g-" + i}
                : i < 2400 ? new String[]{i % 2 == 0 ? "identity" : "client", "i-" + i}
                : new String[]{"client", "app-" + i});
        when(this.users.findUsersByIds(any(), anyList())).thenAnswer(call -> read("users", call.getArgument(1), RoleManagerAssignmentsConcurrencyTest::user));
        when(this.groups.findGroupsByIds(any(), anyList())).thenAnswer(call -> read("groups", call.getArgument(1), id -> {
            Group g = new Group();
            g.setId(id);
            return g;
        }));
        when(this.identities.findIdentitiesByIds(any(), anyList())).thenAnswer(call -> {
            List<String> ids = call.getArgument(1);
            return read("identities", ids, id -> {
                Identity identity = new Identity();
                identity.setId(id);
                return identity;
            }).filter(identity -> identity.getId().startsWith("i-"));
        });
        when(this.applications.findApplicationsByIds(any(), anyList())).thenAnswer(call -> read("applications", call.getArgument(1), id -> {
            Application a = new Application();
            a.setId(id);
            return a;
        }));

        expectInOrder(3000);

        assertThat(this.statements).containsExactly("users:500", "users:500", "users:100", "groups:500", "groups:100",
                "identities:500", "identities:500", "identities:300", "applications:500", "applications:100");
        assertThat(this.max.get()).as("simultaneous principal reads on the connection").isEqualTo(1);
    }

    private static User user(String id) {
        User u = new User();
        u.setId(id);
        return u;
    }

    private <T> Flux<T> read(String kind, List<String> ids, Function<String, T> row) {
        this.statements.add(kind + ":" + ids.size());
        return Flux.defer(() -> {
            this.max.accumulateAndGet(this.inFlight.incrementAndGet(), Math::max);
            return Flux.fromIterable(ids).map(row).delaySubscription(Duration.ofMillis(5))
                    .doOnComplete(this.inFlight::decrementAndGet);
        });
    }

    private void assignments(int count, Function<Integer, String[]> principal) {
        this.tenant.setId("energie-demo");
        when(this.roles.findRolesAssignment(this.tenant)).thenReturn(Flux.fromStream(() -> IntStream.range(0, count).mapToObj(i -> {
            RoleAssignment a = new RoleAssignment();
            a.setId("a-" + i);
            a.setPrincipalType(principal.apply(i)[0]);
            a.setPrincipalId(principal.apply(i)[1]);
            return new RoleAndAssignment(new Role(), a);
        })));
    }

    private void expectInOrder(int count) {
        // what this test is about is reading the principals, not the permission: the Tenant Administrator passes
        // (the global list has been reserved to them since 2026-10-05)
        RbacService rbac = mock(RbacService.class);
        when(rbac.doIfPermission(any(Tenant.class), anyString(), anyString(), anyString(), org.mockito.ArgumentMatchers.<Flux<Object>>any()))
                .thenAnswer(call -> call.getArgument(4));
        RoleManager manager = new RoleManager(this.roles, new DefaultInstantFactory(), rbac, this.users, this.groups,
                this.identities, this.applications, mock(graal.systems.iam.adapter.ResourceRegistryAdapter.class));

        StepVerifier.create(manager.findRolesAssignment(this.tenant).map(r -> r.getAssignment().getId()).collectList())
                .assertNext(ids -> assertThat(ids).containsExactlyElementsOf(IntStream.range(0, count).mapToObj(i -> "a-" + i).toList()))
                .verifyComplete();
    }
}
