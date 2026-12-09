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
 * Le <strong>vrai</strong> contexte de {@code graal-api} demarre, et sa chaine de securite tient
 * ce qu'elle promet — chantier C7 de la revue du 2026-09-27 (demandes b et c).
 *
 * <h2>Pourquoi ce test manquait</h2>
 * <p>Jusqu'ici, aucun test ne montait le contexte complet ({@code backend/COLLAPSE.md} : « aucun
 * test ne monte le contexte complet ») : chaque module se testait seul, avec sa propre
 * {@code TestApplication}. Or la fusion des poms (C8) va retirer la seule garde qui existait entre
 * les modules — la frontiere Maven. Un bean perdu par un balayage, une chaine de securite qui ne
 * s'enregistre plus (c'est arrive : {@code @EnableWebFluxSecurity} sans {@code @Configuration}), un
 * locataire qui lit les donnees d'un autre : rien de cela ne se voyait avant le demarrage de
 * l'image. Ce test le voit avant.</p>
 *
 * <h2>Ce qui est reel, ce qui est simule</h2>
 * <p>Reels : le {@code main} ({@link GraalApplication#main}), les neuf migrations sur un PostgreSQL
 * jetable, la chaine de securite, la resolution du realm par locataire, la verification de
 * signature, d'expiration et d'emetteur des jetons, le RBAC en base, les routeurs. Simule : le seul
 * appel que la chaine fait a Keycloak, le telechargement des cles publiques ({@link FullContext}).</p>
 */
class GraalApplicationContextTest extends FullContextTest {

    static final String TENANT_A = FullContext.TENANT_A;
    static final String TENANT_B = FullContext.TENANT_B;
    static final String REALM_A = FullContext.REALM_A;
    static final String REALM_B = FullContext.REALM_B;

    /**
     * Deux locataires, leurs administrateurs, une utilisatrice sans affectation, un projet chacun
     * ({@link FullContext#seedTwoTenants()}). Apres le demarrage du contexte, donc des migrations.
     */
    @BeforeEach
    void twoTenants() {
        FullContext.seedTwoTenants();
    }

    @Test
    @DisplayName("le contexte complet demarre par le main, avec la chaine de securite unique et les routeurs")
    void theFullContextStartsThroughTheMainMethod() {
        assertThat(this.context.getBeanNamesForType(org.springframework.security.web.server.SecurityWebFilterChain.class))
                .as("une et une seule chaine de securite (GraalSecurityConfig)")
                .containsExactly("springSecurityFilterChain");
        assertThat(this.context.getBeansOfType(RouterFunctionMapping.class)).as("routeurs WebFlux").isNotEmpty();
        // FullyQualifiedAnnotationBeanNameGenerator, pose par GraalApplication.application() : sans
        // lui, neuf classes homonymes font echouer le demarrage. Le nom d'une configuration
        // importee est son FQCN — preuve que c'est bien le main qui a construit ce contexte.
        assertThat(this.context.containsBeanDefinition(RestApiSecurityConfig.class.getName())).isTrue();
    }

    @Test
    @DisplayName("sans jeton : 401 sur une route protegee")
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
    @DisplayName("GET /me rend remote_user_id (le sub du jeton), au nom du contrat ; POST /projects rend 201 et Location (dettes 14 et 15)")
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
                .bodyValue("{\"name\":\"dette-14-" + java.util.UUID.randomUUID() + "\",\"scope\":\"user\"}")
                .exchange()
                .expectStatus().isCreated()
                .expectHeader().exists("Location")
                // Sans description (facultative) : 500 avant le 2026-10-03 ; badge tiré avec UN « # ».
                .expectBody()
                .jsonPath("$.badge").value(badge -> assertThat((String) badge).matches("#[0-9a-f]{6}"));
    }

    @Test
    @DisplayName("un jeton illisible ou sans iss : 401, pas 500 (CompositeJwtDecoder, 2026-10-03)")
    void aMalformedTokenIsUnauthorizedNotAnError() {
        String withoutIssuer = FullContext.token(REALM_A, "sub-a", FullContext.UI_CLIENT,
                java.util.Collections.singletonMap("iss", null));
        for (String token : new String[]{"pas-un-jwt", "a.b.c", withoutIssuer}) {
            this.client.get().uri("/api/v1/projects")
                    .header("X-Tenant", TENANT_A)
                    .header("Authorization", "Bearer " + token)
                    .exchange()
                    .expectStatus().isUnauthorized();
        }
    }

    @Test
    @DisplayName("le lookup public locataire -> realm repond 200 sans jeton, et rien de plus")
    void theRealmLookupIsPublic() {
        this.client.get().uri("/api/v1/tenants/graal-admin?attribute=realm")
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.id").isEqualTo("graal-admin")
                .jsonPath("$.realm").isEqualTo("admin")
                .jsonPath("$.metadata").doesNotExist();

        // Sans le parametre, c'est la fiche complete : elle reste authentifiee.
        this.client.get().uri("/api/v1/tenants/graal-admin")
                .exchange()
                .expectStatus().isUnauthorized();
    }

    @Test
    @DisplayName("un jeton valide ouvre son locataire : controle positif des refus qui suivent")
    void aValidTokenOpensItsOwnTenant() {
        this.client.get().uri("/api/v1/projects/c7-projet-a")
                .header("Authorization", "Bearer " + FullContext.userToken(REALM_A, "sub-a"))
                .header("X-Tenant", TENANT_A)
                .accept(MediaType.ALL)
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.id").isEqualTo("c7-projet-a")
                .jsonPath("$.name").isEqualTo("Projet A");
        assertThat(FullContext.jwksCalls()).as("la signature est verifiee contre le JWKS du realm").isPositive();
    }

    @Test
    @DisplayName("un jeton d'utilisateur sans aucune affectation est refuse")
    void aUserTokenWithoutAssignmentIsRefused() {
        this.client.get().uri("/api/v1/projects/c7-projet-a")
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
    @DisplayName("un jeton machine sans aucune affectation est refuse (plus de blanc-seing CLIENT)")
    void aClientTokenWithoutAssignmentIsRefused() {
        String agent = FullContext.clientToken(REALM_A, "graal-agent");

        this.client.get().uri("/api/v1/projects/c7-projet-a")
                .header("Authorization", "Bearer " + agent)
                .header("X-Tenant", TENANT_A)
                .accept(MediaType.ALL)
                .exchange()
                // 403 depuis la dette 13 (2026-10-02 : authentifié, sans le droit) ; avant, 400.
                .expectStatus().isEqualTo(HttpStatus.FORBIDDEN)
                .expectBody()
                .jsonPath("$.code").isEqualTo("UNAUTHORIZED")
                .jsonPath("$.name").doesNotExist();

        this.client.post().uri("/api/v1/projects")
                .header("Authorization", "Bearer " + agent)
                .header("X-Tenant", TENANT_A)
                .contentType(MediaType.parseMediaType("application/vnd.graal.systems.v1.project+json"))
                .accept(MediaType.ALL)
                .bodyValue(Map.of("name", "cree par un agent sans droit", "description", "refuse"))
                .exchange()
                .expectStatus().isEqualTo(HttpStatus.FORBIDDEN)
                .expectBody()
                .jsonPath("$.code").isEqualTo("UNAUTHORIZED");
    }

    /**
     * Revue sécurité de rotateIdentitySecret (point 4) : avec le VRAI RBAC, un jeton d'Application
     * sans affectation n'obtient pas de nouveau secret, et rien ne tourne — la base garde son secret
     * (aucun appel à Keycloak n'a donc abouti : une rotation l'aurait réécrit).
     */
    @Test
    @DisplayName("rotation : une Application sans affectation est refusee, et rien ne tourne")
    void anApplicationWithoutAssignmentCannotRotateAnIdentitySecret() {
        String avant = FullContext.queryString("select secret from s_iam.identity where id = '" + FullContext.IDENTITY_A + "'");
        String agent = FullContext.clientToken(REALM_A, "graal-agent");

        this.client.post().uri("/api/v1/identities/" + FullContext.IDENTITY_A + "/secret")
                .header("Authorization", "Bearer " + agent)
                .header("X-Tenant", TENANT_A)
                .accept(MediaType.ALL)
                .exchange()
                // 403 depuis la dette 13 (authentifié, sans le droit) ; qu'aucun secret ne sorte.
                .expectStatus().isEqualTo(HttpStatus.FORBIDDEN)
                .expectBody()
                .jsonPath("$.code").isEqualTo("UNAUTHORIZED")
                .jsonPath("$.secret").doesNotExist();

        assertThat(FullContext.queryString("select secret from s_iam.identity where id = '" + FullContext.IDENTITY_A + "'"))
                .as("le secret en base ne doit pas avoir tourne").isEqualTo(avant);
    }

    @Test
    @DisplayName("rotation : un jeton du realm A presente au locataire B est refuse")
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
     * GET /assignments enrichit chaque affectation de son principal dans UNE transaction, donc sur
     * une seule connexion R2DBC. Deux défauts mesurés sur une base qui a vécu (2026-10-01/02) : un
     * flatMap sans borne débordait la file de la connexion (500), un concatMap direct interbloquait
     * (le curseur des affectations occupe la connexion que la lecture du principal attend : requête
     * suspendue). Seule une vraie base les montre : 300 affectations, réponse 200 dans le délai.
     */
    @Test
    @DisplayName("GET /assignments : 300 affectations sur une vraie base, 200 sans deborder ni interbloquer")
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

        // Tampon du client de test relevé (256 Ko par défaut) : 300 affectations PLUS celles que les autres tests
        // du contexte partagé ont posées dans TENANT_A dépassent 256 Ko selon l'ordre d'exécution (verify du 2026-11-02).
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
    @DisplayName("acces croise : le locataire A ne lit pas le projet du locataire B")
    void aTenantCannotReadAnotherTenantsProject() {
        String alice = FullContext.userToken(REALM_A, "sub-a");

        // Alice est administratrice de SON locataire : le RBAC lui accorde /project/* dans A. Le
        // projet de B n'est pas dans A : le depot le filtre par locataire, et la reponse est un
        // 404 qui ne dit rien de B.
        this.client.get().uri("/api/v1/projects/c7-projet-b")
                .header("Authorization", "Bearer " + alice)
                .header("X-Tenant", TENANT_A)
                .accept(MediaType.ALL)
                .exchange()
                .expectStatus().isNotFound()
                .expectBody()
                .jsonPath("$.code").isEqualTo("PROJECT_NOT_FOUND")
                .jsonPath("$.name").doesNotExist();

        // La liste de A ne contient que A.
        this.client.get().uri("/api/v1/projects")
                .header("Authorization", "Bearer " + alice)
                .header("X-Tenant", TENANT_A)
                .accept(MediaType.ALL)
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$[?(@.id == 'c7-projet-a')]").exists()
                .jsonPath("$[?(@.id == 'c7-projet-b')]").doesNotExist();
    }

    @Test
    @DisplayName("acces croise : un jeton du realm A presente au locataire B est refuse (401)")
    void aTokenOfRealmAIsRejectedByTenantB() {
        String alice = FullContext.userToken(REALM_A, "sub-a");

        // Le decodeur du locataire B n'accepte que les emetteurs .../realms/c7-realm-b (et le realm
        // plateforme) : le jeton d'Alice, bien signe, a le mauvais emetteur.
        this.client.get().uri("/api/v1/projects/c7-projet-b")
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
     * {@code source} et {@code destination} sont OBLIGATOIRES dans {@code merged.yaml}
     * ({@code downloadCode}, {@code verifyCode}) depuis le C7 ; le contrat les disait facultatifs
     * avant. Le predicat du routeur les exigeait : une requete qui les omettait tombait dans le repli
     * du contrat et repondait 501 {@code feature_disabled} — « fonction non activee », alors qu'elle
     * l'est. Elle doit atteindre le handler, qui rend l'erreur de validation (400). Le nom de la
     * methode date d'avant l'alignement du contrat ; il est garde pour la continuite du decompte des
     * tests.
     */
    @Test
    @DisplayName("POST /code?download et ?verify sans source ni destination : erreur de validation, pas 501")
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
     * Les beans que les quatre balayages retrecis au renommage C5 (PR #8, « Changements de
     * perimetre ») couvraient AVANT le renommage, et que plus rien ne prouvait presents au
     * demarrage reel :
     * <ol>
     *   <li>et 2. {@code RestApiConfig} de {@code system/rest-api} et sa {@code TestApplication}
     *       ne balaient plus {@code graal.systems.rest.security} ({@code shared/rest-api-security}) ;</li>
     *   <li value="3">{@code KeycloakConfiguration} d'{@code iam} ne balaie plus
     *       {@link KeycloakTenantIdentityAdapter} de {@code tenant} ;</li>
     *   <li>{@code IdentityConfiguration} de {@code tenant} ne balaie plus les cinq classes
     *       Keycloak d'{@code iam}.</li>
     * </ol>
     * Chacun doit etre la, et UNE fois : deux balayages qui se recouvrent donneraient la meme
     * definition (meme nom FQCN), mais deux definitions d'un meme type seraient un doublon.
     */
    @Test
    @DisplayName("les beans des quatre balayages retrecis au C5 sont presents, chacun une fois")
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
        assertThat(counts).as("nombre de beans par type").allSatisfy((type, count) ->
                assertThat(count).as(type.getName()).isEqualTo(1));
    }
}
