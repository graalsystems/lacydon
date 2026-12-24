// SPDX-License-Identifier: Apache-2.0
package graal.systems.iam.domain;

import graal.systems.core.Tenant;
import graal.systems.core.User;
import graal.systems.core.date.DefaultInstantFactory;
import graal.systems.iam.adapter.LocalUserRepositoryAdapter;
import graal.systems.iam.adapter.RemoteUserRegistryAdapter;
import graal.systems.security.rbac.RbacService;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;

/**
 * The R2DBC adapter throws BEFORE returning its Mono when a NOT NULL field is missing (`bind(name, null)`;
 * `firstname` is optional in the contract). Measured on 2026-10-29: the user stayed in Keycloak, the
 * compensation being attached only to the Mono never built. It must apply in both cases.
 */
class UserCreationCompensationTest {

    private final Tenant tenant = new Tenant();

    @SuppressWarnings("unchecked")
    private UserManager manager(LocalUserRepositoryAdapter local, RemoteUserRegistryAdapter remote) {
        this.tenant.setId("t");
        RbacService rbac = Mockito.mock(RbacService.class);
        Mockito.when(rbac.doIfPermission(any(Tenant.class), anyString(), anyString(), anyString(), any(Mono.class)))
                .thenAnswer(i -> i.getArgument(4));
        return new UserManager(local, remote, rbac, new DefaultInstantFactory(), Mockito.mock(DirectoryReaders.class), NobodyAdministers.of(rbac));
    }

    private static User user() {
        User user = new User();
        user.setUsername("claire");
        return user;
    }

    @Test
    void aLocalAdapterThatThrowsBeforeItsMonoRemovesTheKeycloakUser() {
        LocalUserRepositoryAdapter local = Mockito.mock(LocalUserRepositoryAdapter.class);
        RemoteUserRegistryAdapter remote = Mockito.mock(RemoteUserRegistryAdapter.class);
        Mockito.when(remote.createUser(any(), any())).thenAnswer(i -> Mono.just(i.getArgument(1)));
        Mockito.when(remote.deleteUser(any(), any())).thenReturn(Mono.empty());
        Mockito.when(local.createUser(any(), any()))
                .thenThrow(new IllegalArgumentException("Value for parameter firstname must not be null"));

        StepVerifier.create(manager(local, remote).createUser(this.tenant, user()))
                .expectErrorMessage("Value for parameter firstname must not be null")
                .verify();
        Mockito.verify(remote).deleteUser(Mockito.eq(this.tenant), any(User.class));
    }

    @Test
    void aLocalAdapterThatFailsInItsMonoRemovesTheKeycloakUser() {
        LocalUserRepositoryAdapter local = Mockito.mock(LocalUserRepositoryAdapter.class);
        RemoteUserRegistryAdapter remote = Mockito.mock(RemoteUserRegistryAdapter.class);
        Mockito.when(remote.createUser(any(), any())).thenAnswer(i -> Mono.just(i.getArgument(1)));
        Mockito.when(remote.deleteUser(any(), any())).thenReturn(Mono.empty());
        Mockito.when(local.createUser(any(), any())).thenReturn(Mono.error(new IllegalStateException("db")));

        StepVerifier.create(manager(local, remote).createUser(this.tenant, user())).expectErrorMessage("db").verify();
        Mockito.verify(remote).deleteUser(Mockito.eq(this.tenant), any(User.class));
    }

    @Test
    void aSavedUserIsNotRemoved() {
        LocalUserRepositoryAdapter local = Mockito.mock(LocalUserRepositoryAdapter.class);
        RemoteUserRegistryAdapter remote = Mockito.mock(RemoteUserRegistryAdapter.class);
        Mockito.when(remote.createUser(any(), any())).thenAnswer(i -> Mono.just(i.getArgument(1)));
        Mockito.when(local.createUser(any(), any())).thenAnswer(i -> Mono.just(i.getArgument(1)));

        StepVerifier.create(manager(local, remote).createUser(this.tenant, user())).expectNextCount(1).verifyComplete();
        Mockito.verify(remote, Mockito.never()).deleteUser(any(), any());
    }
}
