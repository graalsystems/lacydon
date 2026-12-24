package graal.systems.app.context;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.app.GraalApplication;
import graal.systems.iam.keycloak.KeycloakConfiguration;
import graal.systems.iam.keycloak.KeycloakRemoteApplicationRegistryAdapter;
import graal.systems.iam.keycloak.KeycloakRemoteIdentityProviderRegistryAdapter;
import graal.systems.iam.keycloak.KeycloakRemoteIdentityRegistryAdapter;
import graal.systems.iam.keycloak.KeycloakRemoteUserRegistryAdapter;
import graal.systems.rest.security.RestApiSecurityConfig;
import graal.systems.rest.security.TenantBasedReactiveAuthenticationManagerResolver;
import graal.systems.tenant.identity.keycloak.KeycloakTenantIdentityAdapter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.reactive.function.server.support.RouterFunctionMapping;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The <strong>real</strong> context of {@code graal-api} starts, and its security chain keeps
 * what it promises — workstream C7 of the 2026-09-27 review (requests b and c).
 *
 * <h2>Why this test was missing</h2>
 * <p>Until now, no test brought up the full context ({@code backend/COLLAPSE.md}: "no
 * test brings up the full context"): each module was tested alone, with its own
 * {@code TestApplication}. But the merge of the poms (C8) will remove the only guard that existed between
 * modules — the Maven boundary. A bean lost by a scan, a security chain that no longer
 * registers (it happened: {@code @EnableWebFluxSecurity} without {@code @Configuration}), a
 * tenant reading another's data: none of this was visible before the image
 * started. This test sees it beforehand.</p>
 *
 * <h2>What is real, what is simulated</h2>
 * <p>Real: the {@code main} ({@link GraalApplication#main}), the nine migrations on a throwaway
 * PostgreSQL, the security chain, the realm resolution per tenant, the verification of
 * signature, expiry and issuer of tokens, RBAC in the database, the routers. Simulated: the only
 * call the chain makes to Keycloak, the download of public keys ({@link FullContext}).</p>
 */
class GraalApplicationContextTest extends FullContextTest {

    static final String TENANT_A = FullContext.TENANT_A;
    static final String TENANT_B = FullContext.TENANT_B;
    static final String REALM_A = FullContext.REALM_A;
    static final String REALM_B = FullContext.REALM_B;

    /**
     * Two tenants, their administrators, a user without assignment, one project each
     * ({@link FullContext#seedTwoTenants()}). After the context starts, hence after the migrations.
     */
    @BeforeEach
    void twoTenants() {
        FullContext.seedTwoTenants();
    }

    @Test
    @DisplayName("the full context starts from main, with the single security chain and the routers")
    void theFullContextStartsThroughTheMainMethod() {
        assertThat(this.context.getBeanNamesForType(org.springframework.security.web.server.SecurityWebFilterChain.class))
                .as("one and only one security chain (GraalSecurityConfig)")
                .containsExactly("springSecurityFilterChain");
        assertThat(this.context.getBeansOfType(RouterFunctionMapping.class)).as("routeurs WebFlux").isNotEmpty();
        // FullyQualifiedAnnotationBeanNameGenerator, set by GraalApplication.application(): without
        // it, nine classes with the same name make startup fail. The name of an imported
        // configuration is its FQCN — proof that it is indeed main that built this context.
        assertThat(this.context.containsBeanDefinition(RestApiSecurityConfig.class.getName())).isTrue();
    }

    @Test
    @DisplayName("without a token: 401 on a protected route")
    void anAnonymousRequestIsRejected() {
        this.client.get().uri("/api/v1/jobs")
                .header("X-Tenant", TENANT_A)
                .exchange()
                .expectStatus().isUnauthorized();
        this.client.get().uri("/api/v1/projects")
                .exchange()
                .expectStatus().isUnauthorized();
    }

    @Test
    @DisplayName("GET /me returns remote_user_id (the token's sub), under the contract's name; POST /projects returns 201 and Location (debts 14 and 15)")
    void meAndCreateProjectFollowTheContract() {
        String alice = FullContext.userToken(REALM_A, "sub-a");
        this.client.get().uri("/api/v1/me")
                .header("X-Tenant", TENANT_A)
                .header("Authorization", "Bearer " + alice)
                .accept(org.springframework.http.MediaType.parseMediaType("application/vnd.graal.systems.v1.user+json"))
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.remote_user_id").isEqualTo("sub-a")
                .jsonPath("$.remoteUserId").doesNotExist();
        org.springframework.http.MediaType project = org.springframework.http.MediaType.parseMediaType("application/vnd.graal.systems.v1.project+json");
        this.client.post().uri("/api/v1/projects")
                .header("X-Tenant", TENANT_A)
                .header("Authorization", "Bearer " + alice)
                .contentType(project).accept(project)
                .bodyValue("{\"name\":\"debt-14-" + java.util.UUID.randomUUID() + "\",\"scope\":\"user\"}")
                .exchange()
                .expectStatus().isCreated()
                .expectHeader().exists("Location")
                // Without a description (optional): 500 before 2026-10-03; badge drawn with ONE "#".
                .expectBody()
                .jsonPath("$.badge").value(badge -> assertThat((String) badge).matches("#[0-9a-f]{6}"));
    }

    @Test
    @DisplayName("an unreadable token or one without iss: 401, not 500 (CompositeJwtDecoder, 2026-10-03)")
    void aMalformedTokenIsUnauthorizedNotAnError() {
        String withoutIssuer = FullContext.token(REALM_A, "sub-a", FullContext.UI_CLIENT,
                java.util.Collections.singletonMap("iss", null));
        for (String token : new String[]{"not-a-jwt", "a.b.c", withoutIssuer}) {
            this.client.get().uri("/api/v1/projects")
                    .header("X-Tenant", TENANT_A)
                    .header("Authorization", "Bearer " + token)
                    .exchange()
                    .expectStatus().isUnauthorized();
        }
    }

    @Test
    @DisplayName("the public tenant -> realm lookup answers 200 without a token, and nothing more")
    void theRealmLookupIsPublic() {
        this.client.get().uri("/api/v1/tenants/graal-admin?attribute=realm")
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.id").isEqualTo("graal-admin")
                .jsonPath("$.realm").isEqualTo("admin")
                .jsonPath("$.metadata").doesNotExist();

        // Without the parameter, it is the full record: it remains authenticated.
        this.client.get().uri("/api/v1/tenants/graal-admin")
                .exchange()
                .expectStatus().isUnauthorized();
    }

    @Test
    @DisplayName("a valid token opens its tenant: positive control of the refusals that follow")
    void aValidTokenOpensItsOwnTenant() {
        this.client.get().uri("/api/v1/projects/c7-project-a")
                .header("Authorization", "Bearer " + FullContext.userToken(REALM_A, "sub-a"))
                .header("X-Tenant", TENANT_A)
                .accept(MediaType.ALL)
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.id").isEqualTo("c7-project-a")
                .jsonPath("$.name").isEqualTo("Project A");
        assertThat(FullContext.jwksCalls()).as("the signature is verified against the realm's JWKS").isPositive();
    }

    @Test
    @DisplayName("a user token without any assignment is refused")
    void aUserTokenWithoutAssignmentIsRefused() {
        this.client.get().uri("/api/v1/projects/c7-project-a")
                .header("Authorization", "Bearer " + FullContext.userToken(REALM_A, "sub-c"))
                .header("X-Tenant", TENANT_A)
                .accept(MediaType.ALL)
                .exchange()
                .expectStatus().isEqualTo(HttpStatus.FORBIDDEN)
                .expectBody()
                .jsonPath("$.code").isEqualTo("UNAUTHORIZED")
                .jsonPath("$.name").doesNotExist();
    }

    @Test
    @DisplayName("a machine token without any assignment is refused (no more CLIENT blank check)")
    void aClientTokenWithoutAssignmentIsRefused() {
        String agent = FullContext.clientToken(REALM_A, "graal-agent");

        this.client.get().uri("/api/v1/projects/c7-project-a")
                .header("Authorization", "Bearer " + agent)
                .header("X-Tenant", TENANT_A)
                .accept(MediaType.ALL)
                .exchange()
                // 403 since debt 13 (2026-10-02: authenticated, without the permission); before, 400.
                .expectStatus().isEqualTo(HttpStatus.FORBIDDEN)
                .expectBody()
                .jsonPath("$.code").isEqualTo("UNAUTHORIZED")
                .jsonPath("$.name").doesNotExist();

        this.client.post().uri("/api/v1/projects")
                .header("Authorization", "Bearer " + agent)
                .header("X-Tenant", TENANT_A)
                .contentType(MediaType.parseMediaType("application/vnd.graal.systems.v1.project+json"))
                .accept(MediaType.ALL)
                .bodyValue(Map.of("name", "created by an agent without the permission", "description", "refuse"))
                .exchange()
                .expectStatus().isEqualTo(HttpStatus.FORBIDDEN)
                .expectBody()
                .jsonPath("$.code").isEqualTo("UNAUTHORIZED");
    }

    /**
     * Security review of rotateIdentitySecret (point 4): with the REAL RBAC, an Application token
     * without assignment does not get a new secret, and nothing is rotated — the database keeps its secret
     * (so no call to Keycloak succeeded: a rotation would have rewritten it).
     */
    @Test
    @DisplayName("rotation: an Application without an assignment is refused, and nothing is rotated")
    void anApplicationWithoutAssignmentCannotRotateAnIdentitySecret() {
        String beforeValue = FullContext.queryString("select secret from s_iam.identity where id = '" + FullContext.IDENTITY_A + "'");
        String agent = FullContext.clientToken(REALM_A, "graal-agent");

        this.client.post().uri("/api/v1/identities/" + FullContext.IDENTITY_A + "/secret")
                .header("Authorization", "Bearer " + agent)
                .header("X-Tenant", TENANT_A)
                .accept(MediaType.ALL)
                .exchange()
                // 403 since debt 13 (authenticated, without the permission); let no secret out.
                .expectStatus().isEqualTo(HttpStatus.FORBIDDEN)
                .expectBody()
                .jsonPath("$.code").isEqualTo("UNAUTHORIZED")
                .jsonPath("$.secret").doesNotExist();

        assertThat(FullContext.queryString("select secret from s_iam.identity where id = '" + FullContext.IDENTITY_A + "'"))
                .as("the secret in the database must not have been rotated").isEqualTo(beforeValue);
    }

    @Test
    @DisplayName("rotation: a token of realm A presented to tenant B is refused")
    void aTokenOfRealmACannotRotateInTenantB() {
        String alice = FullContext.userToken(REALM_A, "sub-a");

        this.client.post().uri("/api/v1/identities/" + FullContext.IDENTITY_A + "/secret")
                .header("Authorization", "Bearer " + alice)
                .header("X-Tenant", TENANT_B)
                .accept(MediaType.ALL)
                .exchange()
                .expectStatus().isUnauthorized();
    }

    /**
     * GET /assignments enriches each assignment with its principal in ONE transaction, hence on
     * a single R2DBC connection. Two defects measured on a database that has lived (2026-10-01/02): an
     * unbounded flatMap overflowed the connection queue (500), a direct concatMap deadlocked
     * (the assignments cursor holds the connection that reading the principal waits for: request
     * suspended). Only a real database shows them: 300 assignments, 200 response within the timeout.
     */
    @Test
    @DisplayName("GET /assignments: 300 assignments on a real database, 200 without overflowing or deadlocking")
    void manyAssignmentsAreListedWithoutExhaustingOrDeadlockingTheConnection() {
        StringBuilder values = new StringBuilder();
        for (int i = 0; i < 300; i++) {
            if (i > 0) {
                values.append(", ");
            }
            values.append("('c7-ra-volume-").append(i).append("', '").append(TENANT_A)
                    .append("', '0000-0000-0000-0010', 'c7-user-a', 'user', 'c7-job-volume-").append(i)
                    .append("', 'job', now(), now())");
        }
        FullContext.sql("insert into s_iam.role_assignment(id, tenant_id, role_id, principal_id, principal_type, "
                + "resource_id, resource_type, created, updated) values " + values + " on conflict do nothing");

        // Test client buffer raised (256 KB by default): 300 assignments PLUS those that the other tests
        // of the shared context set in TENANT_A exceed 256 KB depending on execution order (verify of 2026-11-02).
        this.client.mutate().responseTimeout(java.time.Duration.ofSeconds(20))
                .codecs(c -> c.defaultCodecs().maxInMemorySize(4 * 1024 * 1024)).build()
                .get().uri("/api/v1/assignments")
                .header("Authorization", "Bearer " + FullContext.userToken(REALM_A, "sub-a"))
                .header("X-Tenant", TENANT_A)
                .accept(MediaType.parseMediaType("application/vnd.graal.systems.v1.roleprincipalassignment+json"))
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.length()").value(n -> assertThat((Integer) n).isGreaterThanOrEqualTo(300));
    }

    @Test
    @DisplayName("cross access: tenant A does not read tenant B's project")
    void aTenantCannotReadAnotherTenantsProject() {
        String alice = FullContext.userToken(REALM_A, "sub-a");

        // Alice is administrator of HER tenant: RBAC grants her /project/* in A. B's
        // project is not in A: the repository filters it by tenant, and the response is a
        // 404 that says nothing about B.
        this.client.get().uri("/api/v1/projects/c7-project-b")
                .header("Authorization", "Bearer " + alice)
                .header("X-Tenant", TENANT_A)
                .accept(MediaType.ALL)
                .exchange()
                .expectStatus().isNotFound()
                .expectBody()
                .jsonPath("$.code").isEqualTo("PROJECT_NOT_FOUND")
                .jsonPath("$.name").doesNotExist();

        // A's list contains only A.
        this.client.get().uri("/api/v1/projects")
                .header("Authorization", "Bearer " + alice)
                .header("X-Tenant", TENANT_A)
                .accept(MediaType.ALL)
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$[?(@.id == 'c7-project-a')]").exists()
                .jsonPath("$[?(@.id == 'c7-project-b')]").doesNotExist();
    }

    @Test
    @DisplayName("cross access: a token of realm A presented to tenant B is refused (401)")
    void aTokenOfRealmAIsRejectedByTenantB() {
        String alice = FullContext.userToken(REALM_A, "sub-a");

        // Tenant B's decoder only accepts the issuers .../realms/c7-realm-b (and the platform
        // realm): Alice's token, correctly signed, has the wrong issuer.
        this.client.get().uri("/api/v1/projects/c7-project-b")
                .header("Authorization", "Bearer " + alice)
                .header("X-Tenant", TENANT_B)
                .accept(MediaType.ALL)
                .exchange()
                .expectStatus().isUnauthorized();

        this.client.get().uri("/api/v1/projects")
                .header("Authorization", "Bearer " + alice)
                .header("X-Tenant", TENANT_B)
                .accept(MediaType.ALL)
                .exchange()
                .expectStatus().isUnauthorized();
    }

    /**
     * {@code source} and {@code destination} are MANDATORY in {@code merged.yaml}
     * ({@code downloadCode}, {@code verifyCode}) since C7; the contract said they were optional
     * before. The router predicate required them: a request that omitted them fell into the contract
     * fallback and answered 501 {@code feature_disabled} — "function not enabled", while it
     * is. It must reach the handler, which returns the validation error (400). The method name
     * predates the contract alignment; it is kept for continuity of the test
     * count.
     */
    @Test
    @DisplayName("POST /code?download and ?verify without a source or destination: validation error, not 501")
    void theCodeOperationsValidateTheirOptionalParameters() {
        for (String discriminant : List.of("download", "verify")) {
            this.client.post().uri("/api/v1/code?" + discriminant)
                    .header("Authorization", "Bearer " + FullContext.platformAdminToken())
                    .header("X-Tenant", "graal-admin")
                    .accept(MediaType.ALL)
                    .exchange()
                    .expectStatus().isEqualTo(HttpStatus.BAD_REQUEST)
                    .expectBody()
                    .jsonPath("$.code").isEqualTo("MISSING_PARAMETER");
        }
    }

    /**
     * The beans that the four scans narrowed at the C5 rename (PR #8, "Scope
     * changes") covered BEFORE the rename, and that nothing proved present anymore at
     * real startup:
     * <ol>
     *   <li>and 2. {@code RestApiConfig} of {@code system/rest-api} and its {@code TestApplication}
     *       no longer scan {@code graal.systems.rest.security} ({@code shared/rest-api-security});</li>
     *   <li value="3">{@code KeycloakConfiguration} of {@code iam} no longer scans
     *       {@link KeycloakTenantIdentityAdapter} of {@code tenant};</li>
     *   <li>{@code IdentityConfiguration} of {@code tenant} no longer scans the five Keycloak
     *       classes of {@code iam}.</li>
     * </ol>
     * Each must be there, and ONCE: two overlapping scans would give the same
     * definition (same FQCN name), but two definitions of the same type would be a duplicate.
     */
    @Test
    @DisplayName("the beans of the four scans narrowed at C5 are present, each exactly once")
    void theBeansOfTheFourNarrowedScansArePresentOnce() {
        Map<Class<?>, Integer> counts = new LinkedHashMap<>();
        for (Class<?> type : List.of(
                RestApiSecurityConfig.class,
                TenantBasedReactiveAuthenticationManagerResolver.class,
                KeycloakTenantIdentityAdapter.class,
                KeycloakConfiguration.class,
                KeycloakRemoteApplicationRegistryAdapter.class,
                KeycloakRemoteIdentityProviderRegistryAdapter.class,
                KeycloakRemoteIdentityRegistryAdapter.class,
                KeycloakRemoteUserRegistryAdapter.class)) {
            counts.put(type, this.context.getBeanNamesForType(type).length);
        }
        assertThat(counts).as("number of beans per type").allSatisfy((type, count) ->
                assertThat(count).as(type.getName()).isEqualTo(1));
    }
}
