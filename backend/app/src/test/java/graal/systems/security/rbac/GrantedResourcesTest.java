package graal.systems.security.rbac;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.AuthenticationType;
import graal.systems.core.InternalAuthentication;
import graal.systems.core.Tenant;
import graal.systems.core.User;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** What a principal holds on one type: the set form of {@code hasPermission}. */
class GrantedResourcesTest {

    private final Tenant tenant = tenant("t1");
    private final List<String> queries = new ArrayList<>();

    private AbstractRbacService rbac(Map<String, List<ResourceGrant>> grants, List<String> groups) {
        return new AbstractRbacService() {
            @Override
            protected Flux<ResourceGrant> grantsOf(Tenant t, String principalType, String principalId, String resourceType) {
                GrantedResourcesTest.this.queries.add(principalType + "/" + principalId);
                return Flux.fromIterable(grants.getOrDefault(principalType + "/" + principalId, List.of()));
            }

            @Override
            protected Flux<String> groupsOf(Tenant t, String userId) {
                return Flux.fromIterable(groups);
            }

            @Override
            public Mono<Boolean> hasPermission(Tenant t, Scope scope, String principalType, String principalId) {
                return Mono.just(false);
            }

            @Override
            public Mono<Void> assign(Tenant t, String roleId, String principalType, String principalId, String type, String id) {
                return Mono.empty();
            }
        };
    }

    @Test
    @DisplayName("the union of the user and their groups, one query per principal, wildcards as hasPermission")
    void unionOfUserAndGroups() {
        AbstractRbacService rbac = rbac(Map.of(
                "user/u1", List.of(new ResourceGrant("catalog", "table-1", "/catalog/read"),
                        new ResourceGrant("catalog", "layer-9", "/catalog/edit")),
                "group/g1", List.of(new ResourceGrant("catalog", "database-2", "/catalog/*")),
                "group/g2", List.of(new ResourceGrant("catalog", "table-3", "/*"))), List.of("g1", "g2"));

        GrantedResources granted = as(user("u1", false), rbac.grantedResources(this.tenant, "catalog", "/catalog/read")).block();

        assertThat(granted.all()).isFalse();
        assertThat(granted.ids()).containsExactlyInAnyOrder("table-1", "database-2", "table-3");
        assertThat(this.queries).containsExactly("user/u1", "group/g1", "group/g2");
    }

    @Test
    @DisplayName("a tenant-level right covers everything; a tenant right for another permission covers nothing")
    void tenantLevel() {
        AbstractRbacService rbac = rbac(Map.of(
                "user/u1", List.of(new ResourceGrant("tenant", "t1", "/catalog/read")),
                "user/u2", List.of(new ResourceGrant("tenant", "t1", "/datawarehouse/read"))), List.of());

        assertThat(as(user("u1", false), rbac.grantedResources(this.tenant, "catalog", "/catalog/read")).block().all()).isTrue();
        assertThat(as(user("u2", false), rbac.grantedResources(this.tenant, "catalog", "/catalog/read")).block().isEmpty()).isTrue();
    }

    @Test
    @DisplayName("an assignment of type catalog whose id is the tenant's: not ALL, as hasPermission")
    void catalogAssignmentNamedAfterTheTenant() {
        AbstractRbacService rbac = rbac(Map.of("user/u1", List.of(new ResourceGrant("catalog", "t1", "/catalog/read"))), List.of());

        assertThat(as(user("u1", false), rbac.grantedResources(this.tenant, "catalog", "/catalog/read")).block().all()).isFalse();
    }

    @Test
    @DisplayName("a platform administrator: everything, without a query")
    void platformAdministrator() {
        AbstractRbacService rbac = rbac(Map.of(), List.of());

        assertThat(as(user("root", true), rbac.grantedResources(this.tenant, "catalog", "/catalog/read")).block().all()).isTrue();
        assertThat(this.queries).isEmpty();
    }

    @Test
    @DisplayName("a machine client has its own assignments only, no group; a named principal needs no security context")
    void clientAndNamedPrincipal() {
        AbstractRbacService rbac = rbac(Map.of(
                "client/app", List.of(new ResourceGrant("catalog", "table-1", "/catalog/read")),
                "user/u1", List.of(),
                "group/g1", List.of(new ResourceGrant("catalog", "table-2", "/catalog/read"))), List.of("g1"));

        assertThat(rbac.grantedResources(this.tenant, "catalog", "/catalog/read", "client", "app").block().ids())
                .containsExactly("table-1");
        assertThat(this.queries).containsExactly("client/app");
        assertThat(rbac.grantedResources(this.tenant, "catalog", "/catalog/read", "user", "u1").block().ids())
                .containsExactly("table-2");
    }

    private InternalAuthentication user(String id, boolean admin) {
        User user = new User();
        user.setId(id);
        return new InternalAuthentication("t1", AuthenticationType.USER, user, id, List.of(), admin, null);
    }

    private static <T> Mono<T> as(InternalAuthentication authentication, Mono<T> mono) {
        return mono.contextWrite(ReactiveSecurityContextHolder.withAuthentication(authentication));
    }

    private static Tenant tenant(String id) {
        Tenant t = new Tenant();
        t.setId(id);
        return t;
    }
}
