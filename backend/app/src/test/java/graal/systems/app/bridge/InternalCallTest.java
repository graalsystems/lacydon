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
 * L'identite des ponts est EXACTEMENT celle que l'appel HTTP interne produisait : ni plus de droits
 * (un pont qui contournerait un controle), ni moins (un pont qui casserait l'inscription publique
 * ou l'envoi d'un courriel de facturation).
 */
class InternalCallTest {

    private final InternalCall internalCall = new InternalCall("https://identity.graal.test/,http://keycloak:8080",
            "graal-internal", "platform-admin");

    @Test
    @DisplayName("l'authentification est celle du jeton interne : CLIENT, sans utilisateur, isAdmin faux")
    void theAuthenticationIsTheOneTheInternalTokenProduced() {
        InternalAuthentication authentication = this.internalCall.authentication("energie-demo");

        // new InternalAuthentication(tenantId, CLIENT, null, jwt, null, false, null) :
        // la ligne du resolveur de la chaine de securite pour un jeton machine.
        assertThat(authentication.getType()).isEqualTo(AuthenticationType.CLIENT);
        assertThat(authentication.getTenantId()).isEqualTo("energie-demo");
        assertThat(authentication.getUser()).isNull();
        assertThat(authentication.isAdmin()).isFalse();
        assertThat(authentication.isAuthenticated()).isTrue();

        Jwt jwt = (Jwt) authentication.getPrincipal();
        assertThat(jwt.getClaimAsString("iss")).isEqualTo("https://identity.graal.test/realms/admin");
        assertThat(jwt.getIssuer().toString()).endsWith(SharedConstants.ADMIN_REALM_FULL);
        assertThat(jwt.getClaimAsString("azp")).isEqualTo("graal-internal");
        assertThat(jwt.getClaimAsString("user")).as("aucun utilisateur : un jeton machine").isNull();
        assertThat(jwt.<Map<String, Object>>getClaim("realm_access")).containsEntry("roles", List.of("platform-admin"));
    }

    @Test
    @DisplayName("sans emetteur configure, l'origine par defaut garde le suffixe realms/admin")
    void theDefaultIssuerStillEndsWithThePlatformRealm() {
        InternalCall bare = new InternalCall("", "", "platform-admin");
        Jwt jwt = (Jwt) bare.authentication("t").getPrincipal();

        assertThat(jwt.getIssuer().toString()).isEqualTo(InternalCall.DEFAULT_ISSUER_ORIGIN + "/realms/admin");
        assertThat(jwt.getClaimAsString("azp")).isEqualTo("graal-api");
    }

    @Test
    @DisplayName("le RBAC accorde, par la branche « jeton machine du realm plateforme », et par elle seule")
    void theRbacGrantsThroughTheInternalPlatformTokenBranch() {
        Tenant tenant = tenant("energie-demo");
        Scope scope = Scope.of("project", "p1", "/project/delete");

        Boolean granted = this.internalCall.as("energie-demo", new DenyingRbacService().hasPermission(tenant, scope)).block();
        assertThat(granted).isTrue();

        // Le meme appel, sans le role realm : il tombe sur les affectations en base (ici : aucune).
        // C'est la preuve que l'acces vient du role porte par le jeton, pas d'un blanc-seing du pont.
        InternalCall withoutRole = new InternalCall("", "graal-internal", "un-autre-role");
        DenyingRbacService rbac = new DenyingRbacService();
        rbac.setAdminRealmRole("platform-admin");
        Boolean refused = withoutRole.as("energie-demo", rbac.hasPermission(tenant, scope)).block();
        assertThat(refused).isFalse();
        assertThat(rbac.askedFor).isEqualTo("client/graal-internal");
    }

    @Test
    @DisplayName("l'appel interne est administrateur de la plateforme, jamais un administrateur HUMAIN ; l'identité système non plus")
    void theInternalCallIsNeverAHumanPlatformAdministrator() {
        DenyingRbacService rbac = new DenyingRbacService();
        rbac.setAdminRealmRole("platform-admin");
        assertThat(this.internalCall.as("operateur", rbac.isPlatformAdministrator()).block()).isTrue();
        assertThat(this.internalCall.as("operateur", rbac.isHumanPlatformAdministrator()).block()).isFalse();

        InternalAuthentication system = graal.systems.core.SystemAuthentications.system("operateur", "http://graal-api.internal");
        assertThat(system.isAdmin()).as("l'identité système porte isAdmin").isTrue();
        assertThat(rbac.isHumanPlatformAdministrator()
                .contextWrite(ReactiveSecurityContextHolder.withAuthentication(system)).block()).isFalse();

        Jwt jwt = Jwt.withTokenValue("jeton-humain").header("alg", "none").subject("vincent").build();
        InternalAuthentication human = new InternalAuthentication(SharedConstants.ADMIN_TENANT, AuthenticationType.USER,
                User.builder().id("u-vincent").build(), jwt, List.of(), true, null);
        assertThat(rbac.isHumanPlatformAdministrator()
                .contextWrite(ReactiveSecurityContextHolder.withAuthentication(human)).block()).isTrue();

        InternalAuthentication tenantAdmin = new InternalAuthentication("operateur", AuthenticationType.USER,
                User.builder().id("u-claire").build(), jwt, List.of(), false, null);
        assertThat(rbac.isHumanPlatformAdministrator()
                .contextWrite(ReactiveSecurityContextHolder.withAuthentication(tenantAdmin)).block()).isFalse();
    }

    @Test
    @DisplayName("l'identite de l'appelant est REMPLACEE, comme a la frontiere HTTP")
    void theCallersIdentityIsReplaced() {
        InternalAuthentication caller = new InternalAuthentication("autre", AuthenticationType.USER,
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
    @DisplayName("un Flux voit la meme identite, et chaque abonnement recoit un jeton neuf")
    void aFluxSeesTheSameIdentity() {
        Flux<Authentication> flux = this.internalCall.as("energie-demo",
                Flux.range(0, 2).flatMap(i -> currentAuthentication()));

        List<Authentication> seen = flux.collectList().block();
        assertThat(seen).hasSize(2).allSatisfy(a ->
                assertThat(((InternalAuthentication) a).getType()).isEqualTo(AuthenticationType.CLIENT));
    }

    @Test
    @DisplayName("aucun appel bloquant : utilisable depuis un fil non bloquant de Reactor")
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

    /** Aucune affectation en base : seule une branche « jeton » peut accorder. */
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
