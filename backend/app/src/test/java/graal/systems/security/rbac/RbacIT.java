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
 * The RBAC fix of S3: <strong>a client token of a tenant realm now only gets what
 * its subject is entitled to do</strong>.
 *
 * <p>The legacy answered {@code Mono.just(true)} to any token of type {@code CLIENT}, under a
 * comment {@code // TODO check the permissions of the identity!!!!}. An MCP agent, the
 * {@code proxy} client of workspaces, or any confidential client created by hand in
 * a tenant's realm was therefore administrator of that tenant. It is prerequisite no. 1 of
 * act 7 of the demo ({@code docs/relaunch-plan.md} §2, "correctifs obligatoires").</p>
 *
 * <p>The class under test is {@link AbstractRbacService} itself: it is what carries the
 * decision. The resolution of assignments ({@code s_iam.role_assignment}) is replaced by an
 * in-memory table that <strong>records each pair {@code (principal_type, principal_id)}
 * queried</strong> — that is what allows proving not only the refusal, but also
 * <em>the identity under which</em> the question was asked.</p>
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

    // --- the legacy hole, closed again --------------------------------------------------------

    @Test
    @DisplayName("a client token of a tenant realm WITHOUT an assignment is refused (the legacy hole)")
    void clientTokenOfATenantRealmWithoutAssignmentIsDenied() {
        StepVerifier.create(this.rbac.hasPermission(TENANT, READ_JOB)
                        .contextWrite(withAuthentication(clientOfTenantRealm("agent-mcp-1"))))
                .expectNext(false)
                .verifyComplete();

        // ... and the question was indeed asked under the client's identity, not dodged.
        assertThat(this.rbac.asked).containsExactly("client/agent-mcp-1");
    }

    @Test
    @DisplayName("a client token of a tenant realm gets EXACTLY its assignments, no more, no less")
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
    @DisplayName("a client token does not inherit the assignments of another client")
    void clientTokenDoesNotInheritAnotherClientAssignments() {
        this.rbac.grant("client", "agent-mcp-1", "/*");

        StepVerifier.create(this.rbac.hasPermission(TENANT, DELETE_PROJECT)
                        .contextWrite(withAuthentication(clientOfTenantRealm("agent-mcp-2"))))
                .expectNext(false)
                .verifyComplete();

        assertThat(this.rbac.asked).containsExactly("client/agent-mcp-2");
    }

    @Test
    @DisplayName("a refusal really blocks the operation: doIfPermission raises UNAUTHORIZED and produces nothing")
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
    @DisplayName("same for a Flux: no row comes out")
    void deniedClientTokenGetsNoRow() {
        StepVerifier.create(this.rbac.doIfPermission(TENANT, DELETE_PROJECT, Flux.just("a", "b"))
                        .contextWrite(withAuthentication(clientOfTenantRealm("agent-mcp-1"))))
                .verifyError(InternalException.class);
    }

    // --- the platform's internal calls remain possible ----------------------------------------

    @Test
    @DisplayName("a machine token of the platform realm carrying platform-admin keeps the blank check")
    void machineTokenOfThePlatformRealmWithTheRoleIsGranted() {
        StepVerifier.create(this.rbac.hasPermission(TENANT, DELETE_PROJECT)
                        .contextWrite(withAuthentication(machineTokenOfAdminRealm("graal-internal", "platform-admin"))))
                .expectNext(true)
                .verifyComplete();

        assertThat(this.rbac.asked).isEmpty();
    }

    @Test
    @DisplayName("a machine token of the platform realm WITHOUT platform-admin falls back on its assignments")
    void machineTokenOfThePlatformRealmWithoutTheRoleFallsBackToAssignments() {
        StepVerifier.create(this.rbac.hasPermission(TENANT, DELETE_PROJECT)
                        .contextWrite(withAuthentication(machineTokenOfAdminRealm("any-client"))))
                .expectNext(false)
                .verifyComplete();

        assertThat(this.rbac.asked).containsExactly("client/any-client");
    }

    @Test
    @DisplayName("the required role is configurable, and empty = legacy behavior on the platform realm")
    void theRequiredRealmRoleIsConfigurable() {
        this.rbac.setAdminRealmRole("");

        StepVerifier.create(this.rbac.hasPermission(TENANT, DELETE_PROJECT)
                        .contextWrite(withAuthentication(machineTokenOfAdminRealm("any-client"))))
                .expectNext(true)
                .verifyComplete();
    }

    @Test
    @DisplayName("the platform realm cannot be impersonated by an issuer suffix")
    void aLookAlikeIssuerIsNotThePlatformRealm() {
        Jwt jwt = jwt(KC + "/realms/not-admin", "graal-internal", Map.of("realm_access", Map.of("roles", List.of("platform-admin"))));

        StepVerifier.create(this.rbac.hasPermission(TENANT, DELETE_PROJECT)
                        .contextWrite(withAuthentication(new InternalAuthentication(
                                TENANT.getId(), AuthenticationType.CLIENT, null, jwt, null, false, null))))
                .expectNext(false)
                .verifyComplete();
    }

    // --- the existing paths do not change ------------------------------------------------------

    // --- R2.1: an Application no longer inherits from its creator -----------------------------

    @Test
    @DisplayName("R2.1: an Application (user claim) NO LONGER INHERITS its creator's permissions")
    void anApplicationNoLongerInheritsItsOwnerRights() {
        this.rbac.grant("user", "u-42", "/job/*");

        StepVerifier.create(this.rbac.hasPermission(TENANT, READ_JOB)
                        .contextWrite(withAuthentication(application("app-1", "u-42"))))
                .expectNext(false)
                .verifyComplete();

        // The question is asked under the Application's identity, never under the creator's.
        assertThat(this.rbac.asked).containsExactly("client/app-1");
    }

    @Test
    @DisplayName("R2.1: an Application assigned to project A gets A, not B; revocation brings it back to nothing")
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

    // --- R2.1: assignments to a group apply to its members ------------------------------------

    @Test
    @DisplayName("R2.1: a user member of a group assigned to the project gets the permission; a non-member does not")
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
    @DisplayName("R2.1: group membership only counts for a user, not for a client token")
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
    @DisplayName("the platform administrator is still granted without querying the database")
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
    @DisplayName("a user goes through their assignments, as before")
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

    // --- automatic assignment on creation -----------------------------------------------------

    @Test
    @DisplayName("assignForCurrentUser writes role/principal in the RIGHT order (the legacy swapped them)")
    void assignForCurrentUserWritesTheRoleAndThePrincipalInTheRightOrder() {
        User user = new User();
        user.setId("u-7");

        StepVerifier.create(this.rbac.assignForCurrentUser(TENANT, "project-owner", "project", "prj-9")
                        .contextWrite(withAuthentication(new InternalAuthentication(
                                TENANT.getId(), AuthenticationType.USER, user, null, null, false, null))))
                .verifyComplete();

        // Legacy: role_id="user", principal_type="u-7", principal_id="project-owner" — a row
        // that findPermissionsForPrincipalAndResource(tenant, "user", "u-7", ...) never finds.
        assertThat(this.rbac.assigned).containsExactly("user/u-7 -> project-owner on project/prj-9");
    }

    @Test
    @DisplayName("assignForCurrentUser assigns the role TO THE CLIENT (and no longer raises an NPE on getUser())")
    void assignForCurrentUserWorksForAMachineToken() {
        StepVerifier.create(this.rbac.assignForCurrentUser(TENANT, "project-owner", "project", "prj-9")
                        .contextWrite(withAuthentication(clientOfTenantRealm("agent-mcp-1"))))
                .verifyComplete();

        assertThat(this.rbac.assigned).containsExactly("client/agent-mcp-1 -> project-owner on project/prj-9");
    }

    @Test
    @DisplayName("assignForCurrentUser refuses when the token carries no identifiable subject")
    void assignForCurrentUserRefusesAnAnonymousToken() {
        StepVerifier.create(this.rbac.assignForCurrentUser(TENANT, "project-owner", "project", "prj-9")
                        .contextWrite(withAuthentication(new InternalAuthentication(
                                TENANT.getId(), AuthenticationType.CLIENT, null, null, null, false, null))))
                .verifyError(InternalException.class);

        assertThat(this.rbac.assigned).isEmpty();
    }

    // --- tooling -----------------------------------------------------------------------------

    private static Context withAuthentication(InternalAuthentication authentication) {
        return ReactiveSecurityContextHolder.withAuthentication(authentication);
    }

    /** A confidential client of the TENANT's realm: it is the case that granted everything. */
    private static InternalAuthentication clientOfTenantRealm(String clientId) {
        return new InternalAuthentication(TENANT.getId(), AuthenticationType.CLIENT, null,
                jwt(KC + "/realms/" + TENANT.getRealm(), clientId, Map.of()), null, false, null);
    }

    /** A service account of the PLATFORM realm (graal-internal, graal-seed). */
    private static InternalAuthentication machineTokenOfAdminRealm(String clientId, String... realmRoles) {
        Map<String, Object> claims = realmRoles.length == 0
                ? Map.of()
                : Map.of("realm_access", Map.of("roles", List.of(realmRoles)));
        return new InternalAuthentication(TENANT.getId(), AuthenticationType.CLIENT, null,
                jwt(KC + "/realms/admin", clientId, claims), null, false, null);
    }

    /**
     * A "graal Application": client_credentials. Its Keycloak client carried (and, for clients
     * created before R2.1, still carries) a {@code user} claim frozen on its
     * creator; the resolver now classifies it as CLIENT and ignores it.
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
     * Replaces {@code LocalRbacServiceImpl}: same contract ({@code s_iam.role_assignment} filtered
     * on {@code principal_type} / {@code principal_id}) without a database, and above all it
     * <strong>records</strong> under which identity each question was asked.
     */
    private static final class RecordingRbacService extends AbstractRbacService {

        private final Map<String, List<String>> permissions = new ConcurrentHashMap<>();
        private final List<String> asked = new ArrayList<>();
        private final List<String> assigned = new ArrayList<>();

        private final Map<String, List<String>> onResource = new ConcurrentHashMap<>();
        private final Map<String, List<String>> groups = new ConcurrentHashMap<>();

        /** An assignment valid on any resource (like an assignment on the tenant). */
        void grant(String principalType, String principalId, String... permissions) {
            this.permissions.put(principalType + "/" + principalId, List.of(permissions));
        }

        /** An assignment carried by ONE resource. */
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

        /** Signature of the contract: {@code (tenant, roleId, principalType, principalId, ...)}. */
        @Override
        public Mono<Void> assign(Tenant tenant, String roleId, String principalType, String principalId, String resourceType, String resourceId) {
            return Mono.fromRunnable(() ->
                    this.assigned.add("%s/%s -> %s on %s/%s".formatted(principalType, principalId, roleId, resourceType, resourceId)));
        }
    }
}
