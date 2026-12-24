package graal.systems.iam.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Identity;
import graal.systems.core.Tenant;
import graal.systems.core.User;
import graal.systems.core.date.DefaultInstantFactory;
import graal.systems.iam.adapter.LocalIdentityRepositoryAdapter;
import graal.systems.iam.adapter.LocalUserRepositoryAdapter;
import graal.systems.iam.adapter.RemoteIdentityRegistryAdapter;
import graal.systems.iam.adapter.RemoteUserRegistryAdapter;
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.RbacService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.mockito.Mockito;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;

/**
 * Debt 17, principal side (2026-10-03): a deleted user or identity takes its
 * assignments with it — AFTER the deletion, never before (nothing is transactional).
 */
class PrincipalDeletionForgetsTest {

    private final Tenant tenant = new Tenant();
    private RbacService rbac;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        this.tenant.setId("t");
        this.rbac = Mockito.mock(RbacService.class);
        Mockito.when(this.rbac.doIfPermission(any(Tenant.class), anyString(), anyString(), anyString(), any(Mono.class)))
                .thenAnswer(i -> i.getArgument(4));
        Mockito.when(this.rbac.forgetPrincipal(any(), anyString(), anyString())).thenReturn(Mono.just(1L));
        Mockito.when(this.rbac.forgetResource(any(), anyString(), anyString())).thenReturn(Mono.just(1L));
    }

    @Test
    @DisplayName("user: deleted (Keycloak then database), THEN their assignments; Keycloak failure: nothing forgotten")
    void userDeletion() {
        LocalUserRepositoryAdapter local = Mockito.mock(LocalUserRepositoryAdapter.class);
        RemoteUserRegistryAdapter remote = Mockito.mock(RemoteUserRegistryAdapter.class);
        User user = new User();
        user.setId("u");
        Mockito.when(local.findUserById(this.tenant, "u")).thenReturn(Mono.just(user));
        Mockito.when(local.deleteUserById(this.tenant, "u")).thenReturn(Mono.empty());
        UserManager manager = new UserManager(local, remote, this.rbac, new DefaultInstantFactory(), Mockito.mock(DirectoryReaders.class), NobodyAdministers.of(this.rbac));

        Mockito.when(remote.deleteUser(this.tenant, user)).thenReturn(Mono.error(new IllegalStateException("keycloak")));
        StepVerifier.create(manager.deleteUserById(this.tenant, "u")).expectErrorMessage("keycloak").verify();
        Mockito.verify(this.rbac, Mockito.never()).forgetPrincipal(any(), anyString(), anyString());

        Mockito.when(remote.deleteUser(this.tenant, user)).thenReturn(Mono.empty());
        StepVerifier.create(manager.deleteUserById(this.tenant, "u")).expectNextCount(1).verifyComplete();
        InOrder order = Mockito.inOrder(local, this.rbac);
        order.verify(local).deleteUserById(this.tenant, "u");
        order.verify(this.rbac).forgetPrincipal(this.tenant, "user", "u");
        Mockito.verify(this.rbac, Mockito.atLeastOnce()).doIfPermission(Mockito.eq(this.tenant), Mockito.eq(CommonActions.USER), Mockito.eq("u"),
                Mockito.eq(CommonActions.USER_DELETE), Mockito.<Mono<Object>>any());
    }

    @Test
    @DisplayName("identity: deleted, THEN its assignments as principal (client) and as resource")
    void identityDeletion() {
        LocalIdentityRepositoryAdapter local = Mockito.mock(LocalIdentityRepositoryAdapter.class);
        RemoteIdentityRegistryAdapter remote = Mockito.mock(RemoteIdentityRegistryAdapter.class);
        Identity identity = new Identity();
        identity.setId("i");
        Mockito.when(local.findIdentityById(this.tenant, "i")).thenReturn(Mono.just(identity));
        Mockito.when(local.deleteIdentityById(this.tenant, "i")).thenReturn(Mono.empty());
        Mockito.when(remote.deleteIdentity(this.tenant, identity)).thenReturn(Mono.empty());
        IdentityManager manager = new IdentityManager(new DefaultInstantFactory(), local, remote, this.rbac, null, NobodyAdministers.of(this.rbac));

        StepVerifier.create(manager.deleteIdentityById(this.tenant, "i")).expectNextCount(1).verifyComplete();
        InOrder order = Mockito.inOrder(local, this.rbac);
        order.verify(local).deleteIdentityById(this.tenant, "i");
        order.verify(this.rbac).forgetPrincipal(this.tenant, "client", "i");
        order.verify(this.rbac).forgetResource(this.tenant, CommonActions.IDENTITY, "i");
    }
}
