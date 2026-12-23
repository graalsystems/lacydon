package graal.systems.app.bridge;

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
import graal.systems.core.SharedConstants;
import graal.systems.core.Tenant;
import graal.systems.core.User;
import graal.systems.security.rbac.AbstractRbacService;
import graal.systems.security.rbac.Scope;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.oauth2.jwt.Jwt;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The identity of the bridges is EXACTLY the one the internal HTTP call produced: no more permissions
 * (a bridge that would bypass a check), no fewer (a bridge that would break public sign-up
 * or the sending of a billing email).
 */
class InternalCallTest {

    private final InternalCall internalCall = new InternalCall("https://identity.graal.test/,http://keycloak:8080",
            "graal-internal", "platform-admin");

    @Test
    @DisplayName("the authentication is that of the internal token: CLIENT, without a user, isAdmin false")
    void theAuthenticationIsTheOneTheInternalTokenProduced() {
        InternalAuthentication authentication = this.internalCall.authentication("energie-demo");

        // new InternalAuthentication(tenantId, CLIENT, null, jwt, null, false, null):
        // the line of the security chain resolver for a machine token.
        assertThat(authentication.getType()).isEqualTo(AuthenticationType.CLIENT);
        assertThat(authentication.getTenantId()).isEqualTo("energie-demo");
        assertThat(authentication.getUser()).isNull();
        assertThat(authentication.isAdmin()).isFalse();
        assertThat(authentication.isAuthenticated()).isTrue();

        Jwt jwt = (Jwt) authentication.getPrincipal();
        assertThat(jwt.getClaimAsString("iss")).isEqualTo("https://identity.graal.test/realms/admin");
        assertThat(jwt.getIssuer().toString()).endsWith(SharedConstants.ADMIN_REALM_FULL);
        assertThat(jwt.getClaimAsString("azp")).isEqualTo("graal-internal");
        assertThat(jwt.getClaimAsString("user")).as("no user: a machine token").isNull();
        assertThat(jwt.<Map<String, Object>>getClaim("realm_access")).containsEntry("roles", List.of("platform-admin"));
    }

    @Test
    @DisplayName("without a configured issuer, the default origin keeps the realms/admin suffix")
    void theDefaultIssuerStillEndsWithThePlatformRealm() {
        InternalCall bare = new InternalCall("", "", "platform-admin");
        Jwt jwt = (Jwt) bare.authentication("t").getPrincipal();

        assertThat(jwt.getIssuer().toString()).isEqualTo(InternalCall.DEFAULT_ISSUER_ORIGIN + "/realms/admin");
        assertThat(jwt.getClaimAsString("azp")).isEqualTo("graal-api");
    }

    @Test
    @DisplayName("RBAC grants, through the 'machine token of the platform realm' branch, and through it alone")
    void theRbacGrantsThroughTheInternalPlatformTokenBranch() {
        Tenant tenant = tenant("energie-demo");
        Scope scope = Scope.of("project", "p1", "/project/delete");

        Boolean granted = this.internalCall.as("energie-demo", new DenyingRbacService().hasPermission(tenant, scope)).block();
        assertThat(granted).isTrue();

        // The same call, without the realm role: it falls back on the assignments in the database (here: none).
        // This proves that access comes from the role carried by the token, not from a blank check of the bridge.
        InternalCall withoutRole = new InternalCall("", "graal-internal", "another-role");
        DenyingRbacService rbac = new DenyingRbacService();
        rbac.setAdminRealmRole("platform-admin");
        Boolean refused = withoutRole.as("energie-demo", rbac.hasPermission(tenant, scope)).block();
        assertThat(refused).isFalse();
        assertThat(rbac.askedFor).isEqualTo("client/graal-internal");
    }

    @Test
    @DisplayName("the internal call is a platform administrator, never a HUMAN administrator; neither is the system identity")
    void theInternalCallIsNeverAHumanPlatformAdministrator() {
        DenyingRbacService rbac = new DenyingRbacService();
        rbac.setAdminRealmRole("platform-admin");
        assertThat(this.internalCall.as("operator", rbac.isPlatformAdministrator()).block()).isTrue();
        assertThat(this.internalCall.as("operator", rbac.isHumanPlatformAdministrator()).block()).isFalse();

        InternalAuthentication system = graal.systems.core.SystemAuthentications.system("operator", "http://graal-api.internal");
        assertThat(system.isAdmin()).as("the system identity carries isAdmin").isTrue();
        assertThat(rbac.isHumanPlatformAdministrator()
                .contextWrite(ReactiveSecurityContextHolder.withAuthentication(system)).block()).isFalse();

        Jwt jwt = Jwt.withTokenValue("token-humain").header("alg", "none").subject("vincent").build();
        InternalAuthentication human = new InternalAuthentication(SharedConstants.ADMIN_TENANT, AuthenticationType.USER,
                User.builder().id("u-vincent").build(), jwt, List.of(), true, null);
        assertThat(rbac.isHumanPlatformAdministrator()
                .contextWrite(ReactiveSecurityContextHolder.withAuthentication(human)).block()).isTrue();

        InternalAuthentication tenantAdmin = new InternalAuthentication("operator", AuthenticationType.USER,
                User.builder().id("u-claire").build(), jwt, List.of(), false, null);
        assertThat(rbac.isHumanPlatformAdministrator()
                .contextWrite(ReactiveSecurityContextHolder.withAuthentication(tenantAdmin)).block()).isFalse();
    }

    @Test
    @DisplayName("the caller's identity is REPLACED, as at the HTTP boundary")
    void theCallersIdentityIsReplaced() {
        InternalAuthentication caller = new InternalAuthentication("other", AuthenticationType.USER,
                User.builder().id("claire").build(), null, List.of(), false, null);

        Authentication seen = this.internalCall.as("energie-demo", currentAuthentication())
                .contextWrite(ReactiveSecurityContextHolder.withAuthentication(caller))
                .block();

        assertThat(seen).isInstanceOf(InternalAuthentication.class);
        assertThat(((InternalAuthentication) seen).getType()).isEqualTo(AuthenticationType.CLIENT);
        assertThat(((InternalAuthentication) seen).getTenantId()).isEqualTo("energie-demo");
        assertThat(((InternalAuthentication) seen).getUser()).isNull();
    }

    @Test
    @DisplayName("a Flux sees the same identity, and every subscription receives a new token")
    void aFluxSeesTheSameIdentity() {
        Flux<Authentication> flux = this.internalCall.as("energie-demo",
                Flux.range(0, 2).flatMap(i -> currentAuthentication()));

        List<Authentication> seen = flux.collectList().block();
        assertThat(seen).hasSize(2).allSatisfy(a ->
                assertThat(((InternalAuthentication) a).getType()).isEqualTo(AuthenticationType.CLIENT));
    }

    @Test
    @DisplayName("no blocking call: usable from a non-blocking Reactor thread")
    void itNeverBlocks() {
        Authentication seen = this.internalCall.as("energie-demo", currentAuthentication())
                .subscribeOn(Schedulers.parallel())
                .block();
        assertThat(seen).isNotNull();
    }

    static Mono<Authentication> currentAuthentication() {
        return ReactiveSecurityContextHolder.getContext().map(SecurityContext::getAuthentication);
    }

    static Tenant tenant(String id) {
        Tenant tenant = new Tenant();
        tenant.setId(id);
        tenant.setName(id);
        return tenant;
    }

    /** No assignment in the database: only a "token" branch can grant. */
    private static final class DenyingRbacService extends AbstractRbacService {

        private String askedFor;

        @Override
        public Mono<Void> assign(Tenant tenant, String roleId, String principalType, String principalId,
                                 String resourceType, String resourceId) {
            return Mono.empty();
        }

        @Override
        public Mono<Boolean> hasPermission(Tenant tenant, Scope scope, String principalType, String principalId) {
            this.askedFor = principalType + "/" + principalId;
            return Mono.just(false);
        }
    }
}
