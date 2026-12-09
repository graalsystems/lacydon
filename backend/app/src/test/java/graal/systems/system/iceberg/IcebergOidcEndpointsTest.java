package graal.systems.system.iceberg;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import graal.systems.core.Tenant;
import graal.systems.system.Job;
import graal.systems.system.JobRun;
import graal.systems.system.port.JobManagerInputPort;
import graal.systems.system.port.TenantManagerInputPort;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.reactive.function.BodyInserters;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;

/**
 * Les routes de l'émetteur OIDC (ADR 0087, ADR 0084 §2), par HTTP : découverte et JWKS que Polaris lit, jeton
 * du client technique de Trino (secret au formulaire ou en Basic), jeton d'un RUN contre son jeton de run
 * (actif, identité qui lit le catalogue : droits projetés, puis JWT ; terminé ou sans droit : refus),
 * renouvellement par échange (RFC 8693), et la règle « interne seulement » (404 derrière un ingress).
 */
class IcebergOidcEndpointsTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String TENANT = "energie-demo";
    private static final String IDENTITY = "8ec9ad4f-2010-4815-bdeb-4a4358850ba9";

    private FakePolaris polaris;
    private IcebergOidcIssuer issuer;
    private PolarisCatalogTest.InMemoryRbac rbac;
    private RunTokens runTokens;
    private JobRun run;
    private WebTestClient client;
    private TenantManagerInputPort tenants;
    private RunTokenAuthenticator authenticator;
    private PolarisCatalog catalog;
    private final java.util.Map<String, Integer> engines = new java.util.concurrent.ConcurrentHashMap<>();

    @BeforeEach
    void start() throws Exception {
        this.issuer = IcebergOidcIssuer.of("http://graal-api-svc.graal.svc/iceberg/oidc",
                IcebergOidcIssuerTest.vaultValue(IcebergOidcIssuerTest.p256()), Duration.ofMinutes(10)).orElseThrow();
        this.polaris = new FakePolaris(this.issuer);
        this.rbac = new PolarisCatalogTest.InMemoryRbac();
        TenantManagerInputPort tenants = Mockito.mock(TenantManagerInputPort.class);
        this.tenants = tenants;
        Mockito.when(tenants.findTenantById(any())).thenAnswer(i -> {
            Tenant t = new Tenant();
            t.setId(i.getArgument(0));
            return Mono.just(t);
        });
        PolarisSettings settings = settings(PolarisSettings.Mode.REST);
        PolarisCatalog catalog = new PolarisCatalog(settings, this.issuer, new PolarisClient(settings, this.issuer), this.rbac, tenants,
                new IcebergCatalogs(new IcebergSettings("", "", "", "graal", "s3://graal-iceberg/", "", "", "us-east-1", "", "", "")));

        this.catalog = catalog;
        catalog.setEngineDirectory((t, dwh) -> {
            Integer g = this.engines.get(t.getId() + "/" + dwh);
            return g == null ? Mono.empty() : Mono.just(g);
        });
        this.runTokens = RunTokens.of("une-cle-de-jetons-de-run-de-test-assez-longue", null, false, Duration.ofHours(24)).orElseThrow();
        JobManagerInputPort jobs = Mockito.mock(JobManagerInputPort.class);
        Job job = new Job();
        job.setId("job-1");
        job.setIdentityId(IDENTITY);
        this.run = new JobRun();
        this.run.setId("run-1");
        this.run.setStatus("running");
        this.run.setCreated(Instant.now());
        Mockito.when(jobs.findJobByJobId(any(), eq("job-1"))).thenReturn(Mono.just(job));
        Mockito.when(jobs.findRunByJobIdAndRunId(any(), eq("job-1"), eq("run-1"))).thenAnswer(i -> Mono.just(this.run));
        JobRun finished = new JobRun();
        finished.setId("run-2");
        finished.setStatus("complete");
        finished.setCreated(Instant.now());
        Mockito.when(jobs.findRunByJobIdAndRunId(any(), eq("job-1"), eq("run-2"))).thenReturn(Mono.just(finished));
        RunTokenAuthenticator authenticator = new RunTokenAuthenticator(this.runTokens, jobs, tenants);
        this.authenticator = authenticator;

        IcebergOidcEndpoints endpoints = new IcebergOidcEndpoints(catalog, authenticator, tenants, "secret-trino");
        this.client = WebTestClient.bindToRouterFunction(RouterFunctions.route()
                        .GET("/autre", r -> ServerResponse.ok().bodyValue("chaine")).build())
                .webFilter(endpoints).build();
    }

    private PolarisSettings settings(PolarisSettings.Mode mode) {
        return new PolarisSettings(mode, this.polaris.url(), "graal", "POLARIS", false, Duration.ofMinutes(5),
                new PolarisSettings.Storage("graal-iceberg", "", "http://rgw:7480", "", "us-east-1", "arn:aws:iam:::role/r", "", "AK", "SK"),
                false, false);
    }

    /** Les rôles de principal que Polaris a reçus pour {@code principal}. */
    private java.util.Set<String> rolesOf(String principal) {
        return this.polaris.principals.getOrDefault(principal, java.util.Set.of());
    }

    @AfterEach
    void stop() {
        this.polaris.close();
    }

    private JsonNode post(String path, Map<String, String> form, int status) {
        org.springframework.util.LinkedMultiValueMap<String, String> f = new org.springframework.util.LinkedMultiValueMap<>();
        form.forEach(f::add);
        byte[] body = this.client.post().uri(path).contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .body(BodyInserters.fromFormData(f)).exchange()
                .expectStatus().isEqualTo(status).expectBody().returnResult().getResponseBody();
        return JSON.readTree(body);
    }

    @Test
    @DisplayName("découverte et JWKS : ce que Polaris lit ; le reste de l'application n'est pas touché")
    void discovery() {
        JsonNode d = JSON.readTree(this.client.get().uri("/iceberg/oidc/.well-known/openid-configuration").exchange()
                .expectStatus().isOk().expectBody().returnResult().getResponseBody());
        assertThat(d.path("issuer").asString("")).isEqualTo("http://graal-api-svc.graal.svc/iceberg/oidc");
        assertThat(d.path("jwks_uri").asString("")).isEqualTo("http://graal-api-svc.graal.svc/iceberg/oidc/jwks");
        JsonNode jwks = JSON.readTree(this.client.get().uri("/iceberg/oidc/jwks").exchange()
                .expectStatus().isOk().expectBody().returnResult().getResponseBody());
        assertThat(jwks.path("keys").get(0).has("d")).isFalse();
        this.client.get().uri("/autre").exchange().expectStatus().isOk();
    }

    @Test
    @DisplayName("interne seulement : derrière un ingress (X-Real-IP, X-Forwarded-For), 404")
    void internalOnly() {
        this.client.get().uri("/iceberg/oidc/jwks").header("X-Real-IP", "1.2.3.4").exchange().expectStatus().isNotFound();
        this.client.post().uri("/iceberg/oidc/token").header("X-Forwarded-For", "1.2.3.4").exchange().expectStatus().isNotFound();
    }

    @Test
    @DisplayName("client technique : bon secret (corps ou Basic) → JWT sub = client, rôles ALL ; mauvais secret, client inconnu, root → 401")
    void technicalClients() throws Exception {
        JsonNode ok = post("/iceberg/oidc/token", Map.of("grant_type", "client_credentials", "client_id", "trino-catalog",
                "client_secret", "secret-trino", "scope", "polaris"), 200);
        JWTClaimsSet claims = SignedJWT.parse(ok.path("access_token").asString("")).getJWTClaimsSet();
        assertThat(claims.getSubject()).isEqualTo("trino-catalog");
        assertThat(claims.getAudience()).containsExactly("polaris");
        assertThat(claims.getStringListClaim("roles")).containsExactly("PRINCIPAL_ROLE:ALL");
        assertThat(ok.path("expires_in").asLong(0)).isEqualTo(600);
        byte[] basic = this.client.post().uri("/iceberg/oidc/token").contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .headers(h -> h.setBasicAuth("trino-catalog", "secret-trino"))
                .body(BodyInserters.fromFormData("grant_type", "client_credentials")).exchange()
                .expectStatus().isOk().expectBody().returnResult().getResponseBody();
        assertThat(SignedJWT.parse(JSON.readTree(basic).path("access_token").asString("")).getJWTClaimsSet().getSubject()).isEqualTo("trino-catalog");
        assertThat(post("/iceberg/oidc/token", Map.of("grant_type", "client_credentials", "client_id", "trino-catalog",
                "client_secret", "mauvais"), 401).path("error").asString("")).isEqualTo("invalid_client");
        post("/iceberg/oidc/token", Map.of("grant_type", "client_credentials", "client_id", "graal-api", "client_secret", "x"), 401);
        // Le principal d'administration de Polaris n'est JAMAIS un client : aucun secret ne le rend.
        post("/iceberg/oidc/token", Map.of("grant_type", "client_credentials", "client_id", "root", "client_secret", "secret-trino"), 401);
        post("/iceberg/oidc/token", Map.of("grant_type", "client_credentials", "client_id", "opa-bridge", "client_secret", "x"), 401);
        // Revue du lot 1, point 4 : AUCUN échange pour un client technique — il repasse par son secret.
        assertThat(post("/iceberg/oidc/token", Map.of("grant_type", IcebergOidcEndpoints.TOKEN_EXCHANGE,
                "subject_token", ok.path("access_token").asString("")), 400).path("error").asString("")).isEqualTo("unsupported_grant_type");
        post("/iceberg/oidc/token", Map.of("grant_type", IcebergOidcEndpoints.TOKEN_EXCHANGE,
                "subject_token", this.issuer.mint("energie-demo~x", "x", Map.of(), Instant.now())), 400);
    }

    @Test
    @DisplayName("échange d'un jeton de run : refusé quand le jeton de run d'origine a dépassé sa durée de vie, même run actif")
    void exchangeBoundedByRunTokenLifetime() {
        this.rbac.grant(tenant(), IDENTITY, "/catalog/read");
        Map<String, Object> claims = new java.util.LinkedHashMap<>();
        claims.put("graal_tenant", TENANT);
        claims.put("graal_client", IDENTITY);
        claims.put("graal_job", "job-1");
        claims.put("graal_run", "run-1");
        claims.put("graal_run_iat", Instant.now().minus(Duration.ofHours(25)).getEpochSecond());
        String old = this.issuer.mint(TENANT + "~" + IDENTITY, "x", claims, Instant.now());
        post("/iceberg/" + TENANT + "/v1/oauth/tokens", Map.of("grant_type", IcebergOidcEndpoints.TOKEN_EXCHANGE, "subject_token", old), 401);
        claims.put("graal_run_iat", Instant.now().minus(Duration.ofHours(1)).getEpochSecond());
        String young = this.issuer.mint(TENANT + "~" + IDENTITY, "x", claims, Instant.now());
        post("/iceberg/" + TENANT + "/v1/oauth/tokens", Map.of("grant_type", IcebergOidcEndpoints.TOKEN_EXCHANGE, "subject_token", young), 200);
    }

    @Test
    @DisplayName("mode jdbc : aucun jeton Polaris pour un run (501 feature_disabled)")
    void jdbcModeRefusesRunTokens() {
        PolarisSettings jdbc = settings(PolarisSettings.Mode.JDBC);
        PolarisCatalog catalog = new PolarisCatalog(jdbc, this.issuer, new PolarisClient(jdbc, this.issuer), this.rbac, this.tenants,
                new IcebergCatalogs(new IcebergSettings("", "", "", "graal", "s3://graal-iceberg/", "", "", "us-east-1", "", "", "")));
        WebTestClient c = WebTestClient.bindToRouterFunction(RouterFunctions.route().GET("/autre", r -> ServerResponse.ok().build()).build())
                .webFilter(new IcebergOidcEndpoints(catalog, this.authenticator, this.tenants, "secret-trino")).build();
        String grt = this.runTokens.issue(TENANT, "job-1", "run-1", IDENTITY, Instant.now());
        c.post().uri("/iceberg/" + TENANT + "/v1/oauth/tokens").contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .body(BodyInserters.fromFormData("grant_type", "client_credentials").with("client_secret", grt)).exchange()
                .expectStatus().isEqualTo(501);
    }

    @Test
    @DisplayName("jeton d'un RUN : actif et lecteur du catalogue → droits projetés puis JWT <locataire>~<identité> ; renouvelable ; mort avec le run")
    void runToken() throws Exception {
        this.rbac.grant(tenant(), IDENTITY, "/catalog/read", "/catalog/edit");
        String grt = this.runTokens.issue(TENANT, "job-1", "run-1", IDENTITY, Instant.now());
        // PyIceberg et Iceberg Java : `credential` sans « : » → client_secret seul.
        JsonNode r = post("/iceberg/" + TENANT + "/v1/oauth/tokens", Map.of("grant_type", "client_credentials",
                "client_secret", grt, "scope", "catalog"), 200);
        JWTClaimsSet c = SignedJWT.parse(r.path("access_token").asString("")).getJWTClaimsSet();
        assertThat(c.getSubject()).isEqualTo(TENANT + "~" + IDENTITY);
        assertThat(c.getStringClaim("graal_run")).isEqualTo("run-1");
        assertThat(c.getStringListClaim("roles")).containsExactly("PRINCIPAL_ROLE:ALL");
        assertThat(rolesOf(TENANT + "~" + IDENTITY)).containsExactlyInAnyOrder("t_energie_demo__read", "t_energie_demo__edit");

        // Iceberg Java renouvelle par échange : accepté tant que le run vit.
        JsonNode exchanged = post("/iceberg/" + TENANT + "/v1/oauth/tokens", Map.of("grant_type", IcebergOidcEndpoints.TOKEN_EXCHANGE,
                "subject_token", r.path("access_token").asString(""), "subject_token_type", "urn:ietf:params:oauth:token-type:access_token"), 200);
        assertThat(SignedJWT.parse(exchanged.path("access_token").asString("")).getJWTClaimsSet().getSubject()).isEqualTo(TENANT + "~" + IDENTITY);
        // Le jeton d'un locataire ne s'échange pas sur le chemin d'un autre.
        post("/iceberg/autre-locataire/v1/oauth/tokens", Map.of("grant_type", IcebergOidcEndpoints.TOKEN_EXCHANGE,
                "subject_token", r.path("access_token").asString("")), 401);
        // Ni un jeton de run sur le chemin d'un autre locataire.
        post("/iceberg/autre-locataire/v1/oauth/tokens", Map.of("grant_type", "client_credentials", "client_secret", grt), 401);
        // Un secret qui n'est pas un jeton de run.
        post("/iceberg/" + TENANT + "/v1/oauth/tokens", Map.of("grant_type", "client_credentials", "client_secret", "secret-trino"), 401);
    }

    @Test
    @DisplayName("run terminé → 401 ; identité sans /catalog/read → 403, et aucun grant posé")
    void refusals() throws Exception {
        String grt = this.runTokens.issue(TENANT, "job-1", "run-1", IDENTITY, Instant.now());
        assertThat(post("/iceberg/" + TENANT + "/v1/oauth/tokens", Map.of("grant_type", "client_credentials", "client_secret", grt), 403)
                .path("error").asString("")).isEqualTo("access_denied");
        assertThat(rolesOf(TENANT + "~" + IDENTITY)).isEmpty();
        this.rbac.grant(tenant(), IDENTITY, "/catalog/read", "/catalog/edit");
        post("/iceberg/" + TENANT + "/v1/oauth/tokens", Map.of("grant_type", "client_credentials", "client_secret", grt), 200);
        assertThat(rolesOf(TENANT + "~" + IDENTITY)).hasSize(2);
        // Revue de sécurité du lot Polaris, point 3 : la lecture perdue, le refus RETIRE aussi les rôles posés.
        this.rbac.revoke(tenant(), IDENTITY, "/catalog/read");
        post("/iceberg/" + TENANT + "/v1/oauth/tokens", Map.of("grant_type", "client_credentials", "client_secret", grt), 403);
        assertThat(rolesOf(TENANT + "~" + IDENTITY)).isEmpty();
        this.rbac.grant(tenant(), IDENTITY, "/catalog/read");
        String grt2 = this.runTokens.issue(TENANT, "job-1", "run-2", IDENTITY, Instant.now());
        post("/iceberg/" + TENANT + "/v1/oauth/tokens", Map.of("grant_type", "client_credentials", "client_secret", grt2), 401);
    }

    private static final String ENGINE_ID = TENANT + "~engine-dwh-1";

    @Test
    @DisplayName("Trino dédié : bon secret de la génération courante → 200 ; mauvais secret, ancienne génération → 401")
    void engineSecretIsChecked() throws Exception {
        this.engines.put(TENANT + "/dwh-1", 0);
        String good = this.issuer.engineSecret(TENANT, "dwh-1", 0);
        JsonNode ok = post("/iceberg/" + TENANT + "/v1/oauth/tokens",
                Map.of("grant_type", "client_credentials", "client_id", ENGINE_ID, "client_secret", good), 200);
        JWTClaimsSet claims = SignedJWT.parse(ok.path("access_token").asString("")).getJWTClaimsSet();
        assertThat(claims.getStringClaim("graal_engine")).isEqualTo("dwh-1");
        // la génération du secret est dans le jeton : le relais refuse un jeton d'une génération périmée
        assertThat(claims.getLongClaim("graal_gen")).isEqualTo(0L);
        post("/iceberg/" + TENANT + "/v1/oauth/tokens",
                Map.of("grant_type", "client_credentials", "client_id", ENGINE_ID, "client_secret", "mauvais"), 401);
        // rotation : la génération monte, l'ancien secret est refusé, le nouveau accepté
        this.engines.put(TENANT + "/dwh-1", 1);
        post("/iceberg/" + TENANT + "/v1/oauth/tokens",
                Map.of("grant_type", "client_credentials", "client_id", ENGINE_ID, "client_secret", good), 401);
        post("/iceberg/" + TENANT + "/v1/oauth/tokens", Map.of("grant_type", "client_credentials", "client_id", ENGINE_ID,
                "client_secret", this.issuer.engineSecret(TENANT, "dwh-1", 1)), 200);
    }

    @Test
    @DisplayName("Trino dédié : entrepôt supprimé → 401 comme un mauvais secret (aucun oracle) ; client_id d'un autre locataire refusé")
    void engineOfDeletedWarehouseOrOtherTenant() {
        String good = this.issuer.engineSecret(TENANT, "dwh-1", 0);
        post("/iceberg/" + TENANT + "/v1/oauth/tokens",
                Map.of("grant_type", "client_credentials", "client_id", ENGINE_ID, "client_secret", good), 401);
        post("/iceberg/" + TENANT + "/v1/oauth/tokens",
                Map.of("grant_type", "client_credentials", "client_id", TENANT + "~engine-jamais-existe", "client_secret", "mauvais"), 401);
        this.engines.put(TENANT + "/dwh-1", 0);
        // le client_id d'un AUTRE locataire sur le chemin de celui-ci n'est jamais un principal de moteur de ce locataire
        int status = this.client.post().uri("/iceberg/" + TENANT + "/v1/oauth/tokens").contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .body(BodyInserters.fromFormData("grant_type", "client_credentials").with("client_id", "autre~engine-dwh-1")
                        .with("client_secret", this.issuer.engineSecret("autre", "dwh-1", 0)))
                .exchange().returnResult(String.class).getStatus().value();
        assertThat(status).isIn(401, 403);
    }

    private static Tenant tenant() {
        Tenant t = new Tenant();
        t.setId(TENANT);
        return t;
    }
}
