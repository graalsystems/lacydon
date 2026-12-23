// SPDX-License-Identifier: Apache-2.0
package graal.systems.iam.domain;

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
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * GET /assignments enriches each assignment with its principal INSIDE a transaction, hence on a
 * single R2DBC connection. An unbounded flatMap stacked one query per assignment there and overflowed
 * the connection's queue ("request queue limit is exceeded", 500, measured on 2026-10-01). The
 * reads must go out one by one.
 */
class RoleManagerAssignmentsConcurrencyTest {

    @Test
    @DisplayName("500 assignments: at most ONE principal read in flight, and all returned in order")
    void principalsAreReadOneAtATime() {
        Tenant tenant = new Tenant();
        tenant.setId("energie-demo");
        RoleRepositoryAdapter roles = mock(RoleRepositoryAdapter.class);
        LocalUserRepositoryAdapter users = mock(LocalUserRepositoryAdapter.class);
        when(roles.findRolesAssignment(tenant)).thenReturn(Flux.fromStream(IntStream.range(0, 500).mapToObj(i -> {
            RoleAssignment a = new RoleAssignment();
            a.setId("a-" + i);
            a.setPrincipalType("user");
            a.setPrincipalId("u-" + i);
            return new RoleAndAssignment(new Role(), a);
        })));
        AtomicInteger enVol = new AtomicInteger();
        AtomicInteger max = new AtomicInteger();
        when(users.findUserById(any(), anyString())).thenAnswer(invocation -> Mono.defer(() -> {
            max.accumulateAndGet(enVol.incrementAndGet(), Math::max);
            User u = new User();
            u.setId(invocation.getArgument(1));
            return Mono.just(u).delayElement(Duration.ofMillis(1)).doOnSuccess(x -> enVol.decrementAndGet());
        }));
        // what this test is about is reading principals one by one, not the permission: the Tenant Administrator passes
        // (the global list has been reserved to them since 2026-10-05)
        RbacService rbac = mock(RbacService.class);
        when(rbac.doIfPermission(org.mockito.ArgumentMatchers.any(graal.systems.core.Tenant.class), org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.<Flux<Object>>any()))
                .thenAnswer(call -> call.getArgument(4));
        RoleManager manager = new RoleManager(roles, new DefaultInstantFactory(), rbac, users,
                mock(LocalGroupRepositoryAdapter.class), mock(LocalIdentityRepositoryAdapter.class), mock(LocalApplicationRepositoryAdapter.class),
                mock(graal.systems.iam.adapter.ResourceRegistryAdapter.class));

        StepVerifier.create(manager.findRolesAssignment(tenant).map(r -> r.getAssignment().getId()).collectList())
                .assertNext(ids -> {
                    assertThat(ids).hasSize(500);
                    assertThat(ids.get(0)).isEqualTo("a-0");
                    assertThat(ids.get(499)).isEqualTo("a-499");
                })
                .verifyComplete();
        assertThat(max.get()).as("simultaneous principal reads on the connection").isEqualTo(1);
    }
}
