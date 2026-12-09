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
 * GET /assignments enrichit chaque affectation de son principal DANS une transaction, donc sur une
 * seule connexion R2DBC. Un flatMap sans borne y empilait une requête par affectation et débordait
 * la file de la connexion (« request queue limit is exceeded », 500, mesuré le 2026-10-01). Les
 * lectures doivent partir une à une.
 */
class RoleManagerAssignmentsConcurrencyTest {

    @Test
    @DisplayName("500 affectations : au plus UNE lecture de principal en vol, et toutes rendues dans l'ordre")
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
        // l'objet du test est la lecture des principaux un à un, pas le droit : le Tenant Administrator passe
        // (la liste globale lui est réservée depuis le 2026-10-05)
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
        assertThat(max.get()).as("lectures de principal simultanées sur la connexion").isEqualTo(1);
    }
}
