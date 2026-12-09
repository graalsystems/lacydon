// SPDX-License-Identifier: Apache-2.0
package graal.systems.iam.api;

import graal.systems.core.AuthenticationType;
import graal.systems.core.InternalAuthentication;
import graal.systems.core.Tenant;
import graal.systems.core.User;
import graal.systems.iam.port.RoleManagerInputPort;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import org.springframework.mock.web.reactive.function.server.MockServerRequest;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.web.reactive.function.server.EntityResponse;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.net.URI;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 2026-10-16 (suite live sur dev) : l'administrateur de la plateforme passe le RBAC sans affectation,
 * mais {@code GET /permissions} lui rendait ses seules affectations en base ({@code []}) et la console
 * grisait tous les boutons de création. Il reçoit désormais {@code /*} pour SES permissions ; sur un
 * autre principal, et pour tout autre appelant, ce sont les affectations en base.
 */
class PermissionHandlerAdminTest {

    private static final String ADMIN_ID = "12e2d11e-d0a2-486b-8437-162e2c41a899";

    private final RoleManagerInputPort roles = Mockito.mock(RoleManagerInputPort.class);
    private final PermissionHandler handler;

    PermissionHandlerAdminTest() {
        Tenant tenant = new Tenant();
        tenant.setId("graal-admin");
        TenantWebArgumentResolver resolver = Mockito.mock(TenantWebArgumentResolver.class);
        Mockito.when(resolver.getTenant(ArgumentMatchers.any())).thenReturn(Mono.just(tenant));
        Mockito.when(this.roles.findPermissionsForPrincipalAndResource(ArgumentMatchers.any(), ArgumentMatchers.any(),
                ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any())).thenReturn(Flux.just("/project/read"));
        this.handler = new PermissionHandler(this.roles, resolver);
    }

    private static InternalAuthentication caller(String userId, boolean admin) {
        User user = new User();
        user.setId(userId);
        return new InternalAuthentication("graal-admin", AuthenticationType.USER, user, userId, List.of(), admin, null);
    }

    @SuppressWarnings("unchecked")
    private List<String> permissionsOf(String principalId, InternalAuthentication caller) {
        MockServerRequest request = MockServerRequest.builder()
                .uri(URI.create("/api/v1/permissions"))
                .queryParam("resource_type", "tenant").queryParam("resource_id", "graal-admin")
                .queryParam("principal_type", "user").queryParam("principal_id", principalId)
                .build();
        ServerResponse response = this.handler.findPermissions(request)
                .contextWrite(ReactiveSecurityContextHolder.withAuthentication(caller))
                .block();
        return (List<String>) ((EntityResponse<?>) response).entity();
    }

    @Test
    @DisplayName("l'administrateur de la plateforme reçoit /* pour ses propres permissions, sans lire la base")
    void aPlatformAdministratorGetsEverythingForHimself() {
        assertThat(permissionsOf(ADMIN_ID, caller(ADMIN_ID, true))).containsExactly("/*");
        Mockito.verifyNoInteractions(this.roles);
    }

    @Test
    @DisplayName("interrogé sur un autre principal, l'administrateur lit les affectations en base")
    void aPlatformAdministratorReadsTheAssignmentsOfSomeoneElse() {
        assertThat(permissionsOf("autre-utilisateur", caller(ADMIN_ID, true))).containsExactly("/project/read");
    }

    @Test
    @DisplayName("un utilisateur ordinaire lit ses affectations en base, jamais /*")
    void aRegularUserReadsHisAssignments() {
        assertThat(permissionsOf("claire", caller("claire", false))).containsExactly("/project/read");
    }
}
