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
import graal.systems.core.InternalException;
import graal.systems.core.Tenant;
import graal.systems.core.User;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;
import reactor.util.context.Context;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Le correctif RBAC du S3 : <strong>un jeton client d'un realm tenant n'obtient plus que ce que
 * son sujet a le droit de faire</strong>.
 *
 * <p>Le legacy repondait {@code Mono.just(true)} a tout jeton de type {@code CLIENT}, sous un
 * commentaire {@code // TODO check the permissions of the identity!!!!}. Un agent MCP, le client
 * {@code proxy} des espaces de travail, ou n'importe quel client confidentiel cree a la main dans
 * le realm d'un locataire etait donc administrateur de ce locataire. C'est le prealable n° 1 de
 * l'acte 7 de la demo ({@code docs/plan-relance.md} §2, « correctifs obligatoires »).</p>
 *
 * <p>La classe sous test est {@link AbstractRbacService} elle-meme : c'est elle qui porte la
 * decision. La resolution des affectations ({@code s_iam.role_assignment}) est remplacee par une
 * table en memoire qui <strong>enregistre chaque couple {@code (principal_type, principal_id)}
 * interroge</strong> — c'est ce qui permet de prouver non seulement le refus, mais aussi
 * <em>l'identite sous laquelle</em> la question a ete posee.</p>
 */
class RbacIT {

    private static final String KC = "http://localhost:8089";
    private static final Tenant TENANT = tenant("energie-demo", "energie-demo");
    private static final Scope READ_JOB = Scope.of("job", "job-1", "/job/read");
    private static final Scope DELETE_PROJECT = Scope.of("project", "prj-1", "/project/delete");

    private RecordingRbacService rbac;

    @BeforeEach
    void setUp() {
        this.rbac = new RecordingRbacService();
    }

    // --- le trou du legacy, referme ------------------------------------------------------------

    @Test
    @DisplayName("un jeton client d'un realm tenant SANS affectation est refuse (le trou du legacy)")
    void clientTokenOfATenantRealmWithoutAssignmentIsDenied() {
        StepVerifier.create(this.rbac.hasPermission(TENANT, READ_JOB)
                        .contextWrite(withAuthentication(clientOfTenantRealm("agent-mcp-1"))))
                .expectNext(false)
                .verifyComplete();

        // ... et la question a bien ete posee sous l'identite du client, pas esquivee.
        assertThat(this.rbac.asked).containsExactly("client/agent-mcp-1");
    }

    @Test
    @DisplayName("un jeton client d'un realm tenant obtient EXACTEMENT ses affectations, ni plus ni moins")
    void clientTokenGetsExactlyItsOwnAssignments() {
        this.rbac.grant("client", "agent-mcp-1", "/job/read");

        StepVerifier.create(this.rbac.hasPermission(TENANT, READ_JOB)
                        .contextWrite(withAuthentication(clientOfTenantRealm("agent-mcp-1"))))
                .expectNext(true)
                .verifyComplete();

        StepVerifier.create(this.rbac.hasPermission(TENANT, DELETE_PROJECT)
                        .contextWrite(withAuthentication(clientOfTenantRealm("agent-mcp-1"))))
                .expectNext(false)
                .verifyComplete();
    }

    @Test
    @DisplayName("un jeton client ne herite pas des affectations d'un autre client")
    void clientTokenDoesNotInheritAnotherClientAssignments() {
        this.rbac.grant("client", "agent-mcp-1", "/*");

        StepVerifier.create(this.rbac.hasPermission(TENANT, DELETE_PROJECT)
                        .contextWrite(withAuthentication(clientOfTenantRealm("agent-mcp-2"))))
                .expectNext(false)
                .verifyComplete();

        assertThat(this.rbac.asked).containsExactly("client/agent-mcp-2");
    }

    @Test
    @DisplayName("un refus bloque reellement l'operation : doIfPermission leve UNAUTHORIZED et ne produit rien")
    void deniedClientTokenNeverReachesTheOperation() {
        List<String> sideEffects = new ArrayList<>();
        Mono<String> operation = Mono.fromCallable(() -> {
            sideEffects.add("executed");
            return "secret";
        });

        StepVerifier.create(this.rbac.doIfPermission(TENANT, DELETE_PROJECT, operation)
                        .contextWrite(withAuthentication(clientOfTenantRealm("agent-mcp-1"))))
                .verifyErrorSatisfies(e -> assertThat(e).isInstanceOf(InternalException.class));

        assertThat(sideEffects).isEmpty();
    }

    @Test
    @DisplayName("idem pour un Flux : aucune ligne ne sort")
    void deniedClientTokenGetsNoRow() {
        StepVerifier.create(this.rbac.doIfPermission(TENANT, DELETE_PROJECT, Flux.just("a", "b"))
                        .contextWrite(withAuthentication(clientOfTenantRealm("agent-mcp-1"))))
                .verifyError(InternalException.class);
    }

    // --- les appels internes de la plateforme restent possibles --------------------------------

    @Test
    @DisplayName("un jeton machine du realm plateforme portant platform-admin garde le blanc-seing")
    void machineTokenOfThePlatformRealmWithTheRoleIsGranted() {
        StepVerifier.create(this.rbac.hasPermission(TENANT, DELETE_PROJECT)
                        .contextWrite(withAuthentication(machineTokenOfAdminRealm("graal-internal", "platform-admin"))))
                .expectNext(true)
                .verifyComplete();

        assertThat(this.rbac.asked).isEmpty();
    }

    @Test
    @DisplayName("un jeton machine du realm plateforme SANS platform-admin retombe sur ses affectations")
    void machineTokenOfThePlatformRealmWithoutTheRoleFallsBackToAssignments() {
        StepVerifier.create(this.rbac.hasPermission(TENANT, DELETE_PROJECT)
                        .contextWrite(withAuthentication(machineTokenOfAdminRealm("un-client-quelconque"))))
                .expectNext(false)
                .verifyComplete();

        assertThat(this.rbac.asked).containsExactly("client/un-client-quelconque");
    }

    @Test
    @DisplayName("le role exige est configurable, et vide = comportement du legacy sur le realm plateforme")
    void theRequiredRealmRoleIsConfigurable() {
        this.rbac.setAdminRealmRole("");

        StepVerifier.create(this.rbac.hasPermission(TENANT, DELETE_PROJECT)
                        .contextWrite(withAuthentication(machineTokenOfAdminRealm("un-client-quelconque"))))
                .expectNext(true)
                .verifyComplete();
    }

    @Test
    @DisplayName("le realm plateforme ne s'usurpe pas par un suffixe d'emetteur")
    void aLookAlikeIssuerIsNotThePlatformRealm() {
        Jwt jwt = jwt(KC + "/realms/not-admin", "graal-internal", Map.of("realm_access", Map.of("roles", List.of("platform-admin"))));

        StepVerifier.create(this.rbac.hasPermission(TENANT, DELETE_PROJECT)
                        .contextWrite(withAuthentication(new InternalAuthentication(
                                TENANT.getId(), AuthenticationType.CLIENT, null, jwt, null, false, null))))
                .expectNext(false)
                .verifyComplete();
    }

    // --- les chemins existants ne changent pas -------------------------------------------------

    // --- R2.1 : une Application n'herite plus de son createur ---------------------------------

    @Test
    @DisplayName("R2.1 : une Application (revendication user) N'HERITE PLUS des droits de son createur")
    void anApplicationNoLongerInheritsItsOwnerRights() {
        this.rbac.grant("user", "u-42", "/job/*");

        StepVerifier.create(this.rbac.hasPermission(TENANT, READ_JOB)
                        .contextWrite(withAuthentication(application("app-1", "u-42"))))
                .expectNext(false)
                .verifyComplete();

        // La question est posee sous l'identite de l'Application, jamais sous celle du createur.
        assertThat(this.rbac.asked).containsExactly("client/app-1");
    }

    @Test
    @DisplayName("R2.1 : une Application affectee au projet A obtient A, pas B ; la revocation la ramene a rien")
    void anApplicationGetsExactlyItsProjectAssignmentUntilRevoked() {
        Scope readA = Scope.of("project", "prj-a", "/project/read");
        Scope readB = Scope.of("project", "prj-b", "/project/read");
        this.rbac.grantOn("client", "app-1", "prj-a", "/project/*");

        StepVerifier.create(this.rbac.hasPermission(TENANT, readA)
                        .contextWrite(withAuthentication(application("app-1", "u-42"))))
                .expectNext(true)
                .verifyComplete();
        StepVerifier.create(this.rbac.hasPermission(TENANT, readB)
                        .contextWrite(withAuthentication(application("app-1", "u-42"))))
                .expectNext(false)
                .verifyComplete();

        this.rbac.revokeOn("client", "app-1", "prj-a");
        StepVerifier.create(this.rbac.hasPermission(TENANT, readA)
                        .contextWrite(withAuthentication(application("app-1", "u-42"))))
                .expectNext(false)
                .verifyComplete();
    }

    // --- R2.1 : les affectations a un groupe valent pour ses membres ---------------------------

    @Test
    @DisplayName("R2.1 : un utilisateur membre d'un groupe affecte au projet obtient le droit ; un non-membre non")
    void aGroupAssignmentAppliesToItsMembers() {
        Scope readA = Scope.of("project", "prj-a", "/project/read");
        this.rbac.grantOn("group", "grp-data", "prj-a", "/project/read");
        this.rbac.member("u-7", "grp-data");

        StepVerifier.create(this.rbac.hasPermission(TENANT, readA)
                        .contextWrite(withAuthentication(user("u-7"))))
                .expectNext(true)
                .verifyComplete();
        assertThat(this.rbac.asked).containsExactly("user/u-7", "group/grp-data");

        StepVerifier.create(this.rbac.hasPermission(TENANT, readA)
                        .contextWrite(withAuthentication(user("u-8"))))
                .expectNext(false)
                .verifyComplete();
    }

    @Test
    @DisplayName("R2.1 : l'appartenance a un groupe ne vaut que pour un utilisateur, pas pour un jeton client")
    void groupMembershipIsNotConsultedForClients() {
        this.rbac.grantOn("group", "grp-data", "prj-a", "/project/read");
        this.rbac.member("agent-mcp-1", "grp-data");

        StepVerifier.create(this.rbac.hasPermission(TENANT, Scope.of("project", "prj-a", "/project/read"))
                        .contextWrite(withAuthentication(clientOfTenantRealm("agent-mcp-1"))))
                .expectNext(false)
                .verifyComplete();
        assertThat(this.rbac.asked).containsExactly("client/agent-mcp-1");
    }

    @Test
    @DisplayName("l'administrateur plateforme reste accorde sans interroger la base")
    void aPlatformAdministratorIsStillGranted() {
        User admin = new User();
        admin.setId("u-admin");

        StepVerifier.create(this.rbac.hasPermission(TENANT, DELETE_PROJECT)
                        .contextWrite(withAuthentication(new InternalAuthentication(
                                TENANT.getId(), AuthenticationType.USER, admin, null, null, true, null))))
                .expectNext(true)
                .verifyComplete();

        assertThat(this.rbac.asked).isEmpty();
    }

    @Test
    @DisplayName("un utilisateur passe par ses affectations, comme avant")
    void aUserStillGoesThroughItsAssignments() {
        this.rbac.grant("user", "u-7", "/job/read");
        User user = new User();
        user.setId("u-7");

        StepVerifier.create(this.rbac.hasPermission(TENANT, READ_JOB)
                        .contextWrite(withAuthentication(new InternalAuthentication(
                                TENANT.getId(), AuthenticationType.USER, user, null, null, false, null))))
                .expectNext(true)
                .verifyComplete();
    }

    // --- l'affectation automatique a la creation ----------------------------------------------

    @Test
    @DisplayName("assignForCurrentUser ecrit role/principal dans le BON ordre (le legacy les inversait)")
    void assignForCurrentUserWritesTheRoleAndThePrincipalInTheRightOrder() {
        User user = new User();
        user.setId("u-7");

        StepVerifier.create(this.rbac.assignForCurrentUser(TENANT, "project-owner", "project", "prj-9")
                        .contextWrite(withAuthentication(new InternalAuthentication(
                                TENANT.getId(), AuthenticationType.USER, user, null, null, false, null))))
                .verifyComplete();

        // Legacy : role_id="user", principal_type="u-7", principal_id="project-owner" — une ligne
        // que findPermissionsForPrincipalAndResource(tenant, "user", "u-7", ...) ne retrouve jamais.
        assertThat(this.rbac.assigned).containsExactly("user/u-7 -> project-owner on project/prj-9");
    }

    @Test
    @DisplayName("assignForCurrentUser affecte le role AU CLIENT (et ne leve plus un NPE sur getUser())")
    void assignForCurrentUserWorksForAMachineToken() {
        StepVerifier.create(this.rbac.assignForCurrentUser(TENANT, "project-owner", "project", "prj-9")
                        .contextWrite(withAuthentication(clientOfTenantRealm("agent-mcp-1"))))
                .verifyComplete();

        assertThat(this.rbac.assigned).containsExactly("client/agent-mcp-1 -> project-owner on project/prj-9");
    }

    @Test
    @DisplayName("assignForCurrentUser refuse quand le jeton ne porte aucun sujet identifiable")
    void assignForCurrentUserRefusesAnAnonymousToken() {
        StepVerifier.create(this.rbac.assignForCurrentUser(TENANT, "project-owner", "project", "prj-9")
                        .contextWrite(withAuthentication(new InternalAuthentication(
                                TENANT.getId(), AuthenticationType.CLIENT, null, null, null, false, null))))
                .verifyError(InternalException.class);

        assertThat(this.rbac.assigned).isEmpty();
    }

    // --- outillage -----------------------------------------------------------------------------

    private static Context withAuthentication(InternalAuthentication authentication) {
        return ReactiveSecurityContextHolder.withAuthentication(authentication);
    }

    /** Un client confidentiel du realm du LOCATAIRE : c'est le cas qui accordait tout. */
    private static InternalAuthentication clientOfTenantRealm(String clientId) {
        return new InternalAuthentication(TENANT.getId(), AuthenticationType.CLIENT, null,
                jwt(KC + "/realms/" + TENANT.getRealm(), clientId, Map.of()), null, false, null);
    }

    /** Un compte de service du realm PLATEFORME (graal-internal, graal-seed). */
    private static InternalAuthentication machineTokenOfAdminRealm(String clientId, String... realmRoles) {
        Map<String, Object> claims = realmRoles.length == 0
                ? Map.of()
                : Map.of("realm_access", Map.of("roles", List.of(realmRoles)));
        return new InternalAuthentication(TENANT.getId(), AuthenticationType.CLIENT, null,
                jwt(KC + "/realms/admin", clientId, claims), null, false, null);
    }

    /**
     * Une « Application graal » : client_credentials. Son client Keycloak portait (et, pour les
     * clients crees avant R2.1, porte encore) une revendication {@code user} figee sur son
     * createur ; le resolveur la classe desormais en CLIENT et l'ignore.
     */
    private static InternalAuthentication application(String clientId, String creatorId) {
        return new InternalAuthentication(TENANT.getId(), AuthenticationType.CLIENT, null,
                jwt(KC + "/realms/" + TENANT.getRealm(), clientId, Map.of("user", creatorId)), null, false, null);
    }

    private static InternalAuthentication user(String userId) {
        User user = new User();
        user.setId(userId);
        return new InternalAuthentication(TENANT.getId(), AuthenticationType.USER, user, null, null, false, null);
    }

    private static Jwt jwt(String issuer, String azp, Map<String, Object> extraClaims) {
        Jwt.Builder builder = Jwt.withTokenValue("token")
                .header("alg", "RS256")
                .issuer(issuer)
                .subject("service-account-" + azp)
                .claim("azp", azp)
                .issuedAt(Instant.now())
                .expiresAt(Instant.now().plusSeconds(300));
        extraClaims.forEach(builder::claim);
        return builder.build();
    }

    private static Tenant tenant(String id, String realm) {
        Tenant tenant = new Tenant();
        tenant.setId(id);
        tenant.setName(id);
        tenant.setRealm(realm);
        return tenant;
    }

    /**
     * Remplace {@code LocalRbacServiceImpl} : meme contrat ({@code s_iam.role_assignment} filtre
     * sur {@code principal_type} / {@code principal_id}) sans base de donnees, et surtout il
     * <strong>enregistre</strong> sous quelle identite chaque question a ete posee.
     */
    private static final class RecordingRbacService extends AbstractRbacService {

        private final Map<String, List<String>> permissions = new ConcurrentHashMap<>();
        private final List<String> asked = new ArrayList<>();
        private final List<String> assigned = new ArrayList<>();

        private final Map<String, List<String>> onResource = new ConcurrentHashMap<>();
        private final Map<String, List<String>> groups = new ConcurrentHashMap<>();

        /** Une affectation valable sur toute ressource (comme une affectation au locataire). */
        void grant(String principalType, String principalId, String... permissions) {
            this.permissions.put(principalType + "/" + principalId, List.of(permissions));
        }

        /** Une affectation portee par UNE ressource. */
        void grantOn(String principalType, String principalId, String resourceId, String... permissions) {
            this.onResource.put(principalType + "/" + principalId + "@" + resourceId, List.of(permissions));
        }

        void revokeOn(String principalType, String principalId, String resourceId) {
            this.onResource.remove(principalType + "/" + principalId + "@" + resourceId);
        }

        void member(String userId, String groupId) {
            this.groups.computeIfAbsent(userId, k -> new ArrayList<>()).add(groupId);
        }

        @Override
        protected Flux<String> groupsOf(Tenant tenant, String userId) {
            return Flux.fromIterable(this.groups.getOrDefault(userId, List.of()));
        }

        @Override
        public Mono<Boolean> hasPermission(Tenant tenant, Scope scope, String principalType, String principalId) {
            return Mono.fromCallable(() -> {
                this.asked.add(principalType + "/" + principalId);
                List<String> granted = new ArrayList<>(this.permissions.getOrDefault(principalType + "/" + principalId, List.of()));
                granted.addAll(this.onResource.getOrDefault(principalType + "/" + principalId + "@" + scope.getId(), List.of()));
                return checkPermissions(scope.getPermission(), granted);
            });
        }

        /** Signature du contrat : {@code (tenant, roleId, principalType, principalId, ...)}. */
        @Override
        public Mono<Void> assign(Tenant tenant, String roleId, String principalType, String principalId, String resourceType, String resourceId) {
            return Mono.fromRunnable(() ->
                    this.assigned.add("%s/%s -> %s on %s/%s".formatted(principalType, principalId, roleId, resourceType, resourceId)));
        }
    }
}
