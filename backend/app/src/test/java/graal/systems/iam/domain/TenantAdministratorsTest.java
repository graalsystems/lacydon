package graal.systems.iam.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.ForbiddenException;
import graal.systems.core.Tenant;
import graal.systems.iam.adapter.RoleRepositoryAdapter;
import graal.systems.security.rbac.RbacService;
import graal.systems.security.rbac.Scope;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;

class TenantAdministratorsTest {

    private final RbacService rbac = Mockito.mock(RbacService.class);
    private final RoleRepositoryAdapter roles = Mockito.mock(RoleRepositoryAdapter.class);
    private final TenantAdministrators administrators = new TenantAdministrators(this.rbac, this.roles);
    private final Tenant tenant = new Tenant();

    @BeforeEach
    void setUp() {
        this.tenant.setId("t");
        Mockito.when(this.rbac.hasPermission(any(Tenant.class), any(Scope.class), anyString(), anyString())).thenReturn(Mono.just(false));
        Mockito.when(this.roles.findGroupIdsForUser(any(), anyString())).thenReturn(Flux.empty());
        caller(false);
    }

    private void caller(boolean administrator) {
        Mockito.when(this.rbac.hasPermission(any(Tenant.class), any(Scope.class))).thenReturn(Mono.just(administrator));
    }

    private void holds(String type, String id) {
        Mockito.when(this.rbac.hasPermission(any(Tenant.class), any(Scope.class), eq(type), eq(id))).thenReturn(Mono.just(true));
    }

    private void passes(Mono<String> guarded) {
        StepVerifier.create(guarded).expectNext("done").verifyComplete();
    }

    private void refused(Mono<String> guarded) {
        StepVerifier.create(guarded).expectError(ForbiddenException.class).verify();
    }

    @Test
    @DisplayName("an ordinary account is anybody's who holds the permission on it")
    void ordinaryAccounts() {
        passes(this.administrators.protectUser(this.tenant, "u", Mono.just("done")));
        passes(this.administrators.protectIdentity(this.tenant, "i", Mono.just("done")));
    }

    @Test
    @DisplayName("an administrator, directly or by a group, and an administering identity: /tenant/admin only")
    void administrators() {
        holds("user", "direct");
        Mockito.when(this.roles.findGroupIdsForUser(this.tenant, "member")).thenReturn(Flux.just("g"));
        holds("group", "g");
        holds("client", "i");
        refused(this.administrators.protectUser(this.tenant, "direct", Mono.just("done")));
        refused(this.administrators.protectUser(this.tenant, "member", Mono.just("done")));
        refused(this.administrators.protectIdentity(this.tenant, "i", Mono.just("done")));
        caller(true);
        passes(this.administrators.protectUser(this.tenant, "member", Mono.just("done")));
        passes(this.administrators.protectIdentity(this.tenant, "i", Mono.just("done")));
    }
}
