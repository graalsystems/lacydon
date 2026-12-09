package graal.systems.system.iceberg;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.AuthenticationType;
import graal.systems.core.InternalAuthentication;
import graal.systems.core.Tenant;
import graal.systems.core.User;
import graal.systems.jdbc.cluster.ReplicaTestDatabase;
import graal.systems.security.rbac.AbstractRbacService;
import graal.systems.security.rbac.Scope;
import graal.systems.system.port.TenantManagerInputPort;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;

import java.sql.Connection;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Ce que graal-api tient dans Polaris (ADR 0087), contre un Polaris en mémoire ({@link FakePolaris}) :
 * catalogue S3 à STS sans clé ni surcharge, droits de la plateforme, namespace et rôles par locataire,
 * PROJECTION du RBAC (écrite à l'usage, RETIRÉE par la réconciliation quand le droit disparaît dans graal,
 * ou quand personne n'aurait dû la poser), enregistrement sans copie et réconciliation inverse sur un vrai
 * PostgreSQL (le catalogue JDBC).
 */
class PolarisCatalogTest {

    private FakePolaris polaris;
    private IcebergOidcIssuer issuer;
    private InMemoryRbac rbac;
    private PolarisCatalog catalog;
    private final Tenant energie = tenant("energie-demo");
    private final Tenant autre = tenant("autre-locataire");

    static Tenant tenant(String id) {
        Tenant t = new Tenant();
        t.setId(id);
        return t;
    }

    PolarisSettings settings(String url, PolarisSettings.Mode mode) {
        return new PolarisSettings(mode, url, "graal", "POLARIS", false, Duration.ofMinutes(5),
                new PolarisSettings.Storage("graal-iceberg", "", "http://rgw.public:7480", "http://rgw.local:7480", "us-east-1",
                        "arn:aws:iam:::role/graal-iceberg-tenant", "", "AK-POLARIS", "SK-POLARIS"), false, false);
    }

    @BeforeEach
    void start() throws Exception {
        this.issuer = IcebergOidcIssuer.of("http://graal-api-svc.graal.svc/iceberg/oidc",
                IcebergOidcIssuerTest.vaultValue(IcebergOidcIssuerTest.p256()), Duration.ofMinutes(10)).orElseThrow();
        this.polaris = new FakePolaris(this.issuer);
        this.rbac = new InMemoryRbac();
        this.catalog = catalog(null);
    }

    PolarisCatalog catalog(IcebergCatalogs jdbc) {
        return catalog(jdbc, settings(this.polaris.url(), PolarisSettings.Mode.REST));
    }

    /** Les drapeaux de la bascule (ADR 0084 §5), le reste comme {@link #settings}. */
    PolarisSettings flags(PolarisSettings.Mode mode, boolean shadowRegister, boolean facadeFrozen, boolean reverse) {
        PolarisSettings b = settings(this.polaris.url(), mode);
        return new PolarisSettings(mode, b.url(), b.catalog(), b.realm(), shadowRegister, b.reconcileEvery(), b.storage(), facadeFrozen, reverse);
    }

    PolarisCatalog catalog(IcebergCatalogs jdbc, PolarisSettings s) {
        TenantManagerInputPort tenants = new TenantManagerInputPort() {
            @Override
            public Mono<Tenant> findTenantById(String id) {
                // « fantome » : un locataire SUPPRIMÉ (ou qui n'a jamais existé).
                return id.startsWith("fantome") ? Mono.empty() : Mono.just(tenant(id));
            }

            @Override
            public Mono<Tenant> findTenantByDomain(String host) {
                return Mono.empty();
            }

            @Override
            public Mono<graal.systems.system.Style> findStyle(Tenant tenant) {
                return Mono.empty();
            }

            @Override
            public Mono<graal.systems.system.Style> updateStyle(Tenant tenant, graal.systems.system.Style oldStyle, graal.systems.system.Style newStyle) {
                return Mono.empty();
            }

            @Override
            public Mono<graal.systems.system.StyleLogo> findLogo(String tenantId) {
                return Mono.empty();
            }

            @Override
            public Mono<graal.systems.system.Style> putLogo(Tenant tenant, String contentType, byte[] content) {
                return Mono.empty();
            }

            @Override
            public Mono<graal.systems.system.Style> deleteLogo(Tenant tenant) {
                return Mono.empty();
            }
        };
        return new PolarisCatalog(s, this.issuer, new PolarisClient(s, this.issuer), this.rbac, tenants,
                jdbc == null ? new IcebergCatalogs(new IcebergSettings("", "", "", "graal", "s3://graal-iceberg/", "", "", "us-east-1", "", "", "")) : jdbc);
    }

    @AfterEach
    void stop() {
        this.polaris.close();
    }

    static InternalAuthentication user(String tenantId, String id) {
        return new InternalAuthentication(tenantId, AuthenticationType.USER, User.builder().id(id).build(), id, List.of(), false, null);
    }

    static InternalAuthentication identity(String tenantId, String azp) {
        Jwt jwt = Jwt.withTokenValue("t").header("alg", "none").issuer("http://kc/realms/" + tenantId).subject("sa").claim("azp", azp)
                .issuedAt(Instant.now()).expiresAt(Instant.now().plusSeconds(60)).build();
        return new InternalAuthentication(tenantId, AuthenticationType.CLIENT, null, jwt, List.of(), false, null);
    }

    String projectAs(Tenant tenant, InternalAuthentication auth) {
        return this.catalog.projectCurrentPrincipal(tenant).contextWrite(ReactiveSecurityContextHolder.withAuthentication(auth)).block();
    }

    /** Les rôles de principal d'un principal de Polaris. */
    List<String> rolesOf(String principal) {
        return new ArrayList<>(this.polaris.principals.getOrDefault(principal, java.util.Set.of()));
    }

    @Test
    @DisplayName("amorce : catalogue INTERNAL à la racine du bucket, S3 à STS sans clé, kmsUnavailable, purge au DROP COUPÉE (ADR 0117) ; Trino : un rôle, un droit")
    void prepare() {
        this.catalog.prepare();
        this.catalog.prepare();
        assertThat(this.polaris.calls.stream().filter(c -> c.equals("POST " + FakePolaris.M + "/catalogs"))).hasSize(1);
        JsonNode c = this.polaris.catalog;
        assertThat(c.path("type").asString("")).isEqualTo("INTERNAL");
        assertThat(c.path("properties").path("default-base-location").asString("")).isEqualTo("s3://graal-iceberg/");
        // ADR 0117 (#446) : Polaris ne purge jamais ; graal-api efface les fichiers lui-même, à débit plafonné.
        assertThat(c.path("properties").path("polaris.config.drop-with-purge.enabled").asString("")).isEqualTo("false");
        JsonNode st = c.path("storageConfigInfo");
        assertThat(st.path("storageType").asString("")).isEqualTo("S3");
        assertThat(st.path("allowedLocations").get(0).asString("")).isEqualTo("s3://graal-iceberg/");
        assertThat(st.path("allowedLocations")).hasSize(1);
        assertThat(st.path("roleArn").asString("")).isEqualTo("arn:aws:iam:::role/graal-iceberg-tenant");
        assertThat(st.path("endpoint").asString("")).isEqualTo("http://rgw.public:7480");
        assertThat(st.path("endpointInternal").asString("")).isEqualTo("http://rgw.local:7480");
        assertThat(st.path("stsEndpoint").asString("")).isEqualTo("http://rgw.local:7480");
        assertThat(st.path("kmsUnavailable").asBoolean(false)).isTrue();
        assertThat(st.path("pathStyleAccess").asBoolean(false)).isTrue();
        // Polaris prend les clés S3 de SON environnement : aucune ne part dans la requête.
        assertThat(c.toString()).doesNotContain("AK-POLARIS").doesNotContain("SK-POLARIS");
        assertThat(this.polaris.catalogRoles.get("graal_trino")).containsExactly(FakePolaris.grant("catalog", "", "CATALOG_MANAGE_CONTENT"));
        assertThat(this.polaris.principalRoles.get("graal_trino")).containsExactly("graal_trino");
        assertThat(rolesOf("trino-catalog")).containsExactly("graal_trino");
    }

    @Test
    @DisplayName("un catalogue existant : propriétés hors liste blanche retirées (alias historiques compris), droits posés hors de graal retirés")
    void driftIsRepaired() {
        this.catalog.prepare();
        ((tools.jackson.databind.node.ObjectNode) this.polaris.catalog.path("properties"))
                .put("polaris.config.allow.unstructured.table.location", "true").put("polaris.config.drop-with-purge.enabled", "true")
                // Alias historique sans préfixe (FeatureConfiguration#legacyCatalogConfig de Polaris 1.8.0).
                .put("allow.overlapping.table.location", "true");
        this.polaris.catalogRoles.get("graal_trino").add(FakePolaris.grant("catalog", "", "CATALOG_MANAGE_ACCESS"));
        this.polaris.principalRoles.get("graal_trino").add("catalog_admin");
        this.polaris.principalRoles.put("pirate", new java.util.LinkedHashSet<>());
        this.polaris.principals.get("trino-catalog").add("pirate");

        this.catalog.reconcile().block();

        JsonNode props = this.polaris.catalog.path("properties");
        assertThat(props.has("polaris.config.allow.unstructured.table.location")).isFalse();
        assertThat(props.has("allow.overlapping.table.location")).isFalse();
        assertThat(props.size()).isEqualTo(2);
        // Remise à false : une purge de Polaris rouvrirait #446 pour tous les locataires.
        assertThat(props.path("polaris.config.drop-with-purge.enabled").asString("")).isEqualTo("false");
        assertThat(props.path("default-base-location").asString("")).isEqualTo("s3://graal-iceberg/");
        assertThat(this.polaris.catalogRoles.get("graal_trino")).containsExactly(FakePolaris.grant("catalog", "", "CATALOG_MANAGE_CONTENT"));
        assertThat(this.polaris.principalRoles.get("graal_trino")).containsExactly("graal_trino");
        assertThat(rolesOf("trino-catalog")).containsExactly("graal_trino");
    }

    @Test
    @DisplayName("namespace du locataire : t_<id>, emplacement calculé sous la base (reprise sans copie), graal.tenant, trois rôles aux droits exacts")
    void tenantNamespace() {
        String ns = this.catalog.ensureTenantNamespace(this.energie).block();
        assertThat(ns).isEqualTo("t_energie_demo");
        JsonNode n = this.polaris.namespaces.get("t_energie_demo");
        assertThat(n.path("properties").path("location").asString("")).isEqualTo("s3://graal-iceberg/t_energie_demo/");
        assertThat(n.path("properties").path("graal.tenant").asString("")).isEqualTo("energie-demo");
        assertThat(this.polaris.catalogRoles.get("t_energie_demo__read")).containsExactlyInAnyOrder(
                FakePolaris.grant("namespace", "t_energie_demo", "NAMESPACE_LIST"),
                FakePolaris.grant("namespace", "t_energie_demo", "NAMESPACE_READ_PROPERTIES"),
                FakePolaris.grant("namespace", "t_energie_demo", "TABLE_READ_DATA"));
        assertThat(this.polaris.catalogRoles.get("t_energie_demo__edit")).containsExactlyInAnyOrder(
                FakePolaris.grant("namespace", "t_energie_demo", "NAMESPACE_CREATE"),
                FakePolaris.grant("namespace", "t_energie_demo", "TABLE_CREATE"),
                FakePolaris.grant("namespace", "t_energie_demo", "TABLE_WRITE_DATA"));
        assertThat(this.polaris.catalogRoles.get("t_energie_demo__delete")).containsExactly(
                FakePolaris.grant("namespace", "t_energie_demo", "TABLE_DROP"));
        // Aucun droit de gestion, d'écriture des propriétés du namespace (graal.tenant), de suppression du namespace
        // ni de VUE (revue de sécurité du lot Polaris, point 1 : une vue redéfinie contournerait le contrôle EXPLAIN).
        assertThat(this.polaris.catalogRoles.entrySet().stream().filter(e -> e.getKey().startsWith("t_")).flatMap(e -> e.getValue().stream()))
                .noneMatch(g -> g.contains("MANAGE") || g.contains("NAMESPACE_WRITE_PROPERTIES") || g.contains("NAMESPACE_DROP")
                        || g.contains("FULL_METADATA") || g.contains("VIEW_"));
        for (String r : List.of("t_energie_demo__read", "t_energie_demo__edit", "t_energie_demo__delete")) {
            assertThat(this.polaris.principalRoles.get(r)).containsExactly(r);
        }
        assertThat(this.catalog.ensureTenantNamespace(this.energie).block()).isEqualTo(ns);
    }

    @Test
    @DisplayName("projection : Reader → lecture, Contributor → lecture+édition, Owner → +suppression, sans droit → aucun rôle ; sujet <locataire>~<id>")
    void projection() {
        this.rbac.grant(this.energie, "u-reader", "/catalog/read");
        this.rbac.grant(this.energie, "u-contrib", "/catalog/read", "/catalog/edit", "/catalog/create", "/catalog/admin");
        this.rbac.grant(this.energie, "u-owner", "/catalog/read", "/catalog/edit", "/catalog/delete");
        assertThat(projectAs(this.energie, user("energie-demo", "u-reader"))).isEqualTo("energie-demo~u-reader");
        projectAs(this.energie, user("energie-demo", "u-contrib"));
        projectAs(this.energie, user("energie-demo", "u-owner"));
        projectAs(this.energie, user("energie-demo", "u-sans-droit"));
        assertThat(rolesOf("energie-demo~u-reader")).containsExactly("t_energie_demo__read");
        assertThat(rolesOf("energie-demo~u-contrib")).containsExactlyInAnyOrder("t_energie_demo__read", "t_energie_demo__edit");
        assertThat(rolesOf("energie-demo~u-owner")).containsExactlyInAnyOrder("t_energie_demo__read", "t_energie_demo__edit", "t_energie_demo__delete");
        assertThat(rolesOf("energie-demo~u-sans-droit")).isEmpty();
        // Un identifiant qui contient le séparateur ne devient jamais un principal (il usurperait un autre locataire).
        assertThatThrownBy(() -> projectAs(this.energie, user("energie-demo", "autre~x")))
                .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    }

    /** Les droits « type|chemin|privilège » attendus du rôle d'un moteur sur {@code ns}. */
    static java.util.Set<String> engineGrants(String ns) {
        java.util.Set<String> out = new java.util.LinkedHashSet<>();
        for (String p : List.of("NAMESPACE_LIST", "NAMESPACE_READ_PROPERTIES", "TABLE_READ_DATA", "TABLE_CREATE", "TABLE_WRITE_DATA", "TABLE_DROP")) {
            out.add(FakePolaris.grant("namespace", ns, p));
        }
        return out;
    }

    @Test
    @DisplayName("ADR 0113, suite 1 : le moteur a SON rôle — lire, créer, écrire, TABLE_DROP sur SON espace seulement ; aucun rôle partagé ; supprimé avec l'entrepôt ; la réconciliation le laisse")
    void enginePrincipal() {
        this.catalog.createEnginePrincipal(this.energie, "dwh1").block();
        String principal = "energie-demo~" + PolarisCatalog.enginePrincipalId("dwh1");
        String role = "t_energie_demo__engine-dwh1";
        // Son seul rôle de principal : le sien ; aucun des rôles partagés avec les jetons de graal.
        assertThat(rolesOf(principal)).containsExactly(role);
        // Son rôle de principal porte son seul rôle de catalogue, aux droits EXACTS, tous sur t_energie_demo.
        assertThat(this.polaris.principalRoles.get(role)).containsExactly(role);
        assertThat(this.polaris.catalogRoles.get(role)).containsExactlyInAnyOrderElementsOf(engineGrants("t_energie_demo"))
                .allMatch(g -> g.startsWith("namespace|t_energie_demo|"))
                .noneMatch(g -> g.contains("CATALOG_") || g.contains("NAMESPACE_CREATE") || g.contains("NAMESPACE_DROP")
                        || g.contains("WRITE_PROPERTIES") || g.contains("MANAGE"));
        // Les rôles partagés gardent leurs droits : aucun TABLE_DROP n'est entré dans __edit.
        assertThat(this.polaris.catalogRoles.get("t_energie_demo__edit")).noneMatch(g -> g.endsWith("TABLE_DROP"));
        // Idempotent : rejoué (cache vidé), rien ne change ; un droit en trop posé à la main est retiré.
        this.polaris.catalogRoles.get(role).add(FakePolaris.grant("catalog", "", "CATALOG_MANAGE_CONTENT"));
        this.polaris.catalogRoles.get(role).add(FakePolaris.grant("namespace", "t_autre_locataire", "TABLE_READ_DATA"));
        PolarisCatalog fresh = catalog(null);
        fresh.createEnginePrincipal(this.energie, "dwh1").block();
        fresh.createEnginePrincipal(this.energie, "dwh1").block();
        assertThat(this.polaris.catalogRoles.get(role)).containsExactlyInAnyOrderElementsOf(engineGrants("t_energie_demo"));
        assertThat(rolesOf(principal)).containsExactly(role);

        // Un second entrepôt a son principal ET son rôle propres ; un moteur d'un autre locataire n'a rien chez energie.
        this.catalog.createEnginePrincipal(this.energie, "dwh2").block();
        this.catalog.createEnginePrincipal(this.autre, "dwh9").block();
        assertThat(this.polaris.principals).containsKeys(principal, "energie-demo~engine-dwh2");
        assertThat(rolesOf("energie-demo~engine-dwh2")).containsExactly("t_energie_demo__engine-dwh2");
        assertThat(rolesOf("autre-locataire~engine-dwh9")).containsExactly("t_autre_locataire__engine-dwh9")
                .noneMatch(r -> r.startsWith("t_energie_demo"));
        assertThat(this.polaris.catalogRoles.get("t_autre_locataire__engine-dwh9")).allMatch(g -> g.startsWith("namespace|t_autre_locataire|"));

        // La réconciliation ne retire pas le rôle d'un moteur dont l'entrepôt existe, et ne le nomme pas « étranger ».
        java.util.Set<String> live = new java.util.HashSet<>(java.util.Set.of("dwh1", "dwh2", "dwh9"));
        this.catalog.setEngineDirectory((t, dwh) -> live.contains(dwh) ? Mono.just(0) : Mono.empty());
        this.catalog.reconcile().block();
        assertThat(rolesOf(principal)).containsExactly(role);
        // Un rôle de moteur posé à la main sur un autre principal lui est retiré.
        this.polaris.principals.get("energie-demo~engine-dwh2").add(role);
        this.catalog.reconcile().block();
        assertThat(rolesOf("energie-demo~engine-dwh2")).containsExactly("t_energie_demo__engine-dwh2");
        // Revue ADR 0113 : l'entrepôt disparu (suppression ratée du principal) → rôles vidés, rôle du moteur supprimé.
        live.remove("dwh2");
        this.catalog.reconcile().block();
        assertThat(rolesOf("energie-demo~engine-dwh2")).isEmpty();
        assertThat(this.polaris.catalogRoles).doesNotContainKey("t_energie_demo__engine-dwh2");
        assertThat(this.polaris.principalRoles).doesNotContainKey("t_energie_demo__engine-dwh2");
        assertThat(rolesOf(principal)).containsExactly(role);
        // Suppression de l'entrepôt : le principal et son rôle disparaissent, l'autre reste ; rejouée, sans effet.
        this.catalog.deleteEnginePrincipal(this.energie, "dwh1").block();
        assertThat(this.polaris.principals).doesNotContainKey(principal).containsKey("energie-demo~engine-dwh2");
        assertThat(this.polaris.catalogRoles).doesNotContainKey(role);
        assertThat(this.polaris.principalRoles).doesNotContainKey(role);
        this.catalog.deleteEnginePrincipal(this.energie, "dwh1").block();
    }

    @Test
    @DisplayName("ADR 0113, suite 1 : un moteur d'AVANT (rôles __read et __edit partagés) passe à son rôle propre à la réconciliation, sans perdre le lac entre les deux")
    void anEngineHoldingTheSharedRolesIsMigrated() {
        this.catalog.namespaceBlocking("energie-demo");
        String principal = "energie-demo~engine-ancien";
        this.polaris.principals.put(principal, new java.util.LinkedHashSet<>(List.of("t_energie_demo__read", "t_energie_demo__edit")));
        this.catalog.setEngineDirectory((t, dwh) -> "ancien".equals(dwh) ? Mono.just(2) : Mono.empty());
        PolarisCatalog.Report r = this.catalog.reconcile().block();
        assertThat(rolesOf(principal)).containsExactly("t_energie_demo__engine-ancien");
        assertThat(this.polaris.catalogRoles.get("t_energie_demo__engine-ancien")).containsExactlyInAnyOrderElementsOf(engineGrants("t_energie_demo"));
        assertThat(r.grantsRemoved()).isEqualTo(2);
        // Le point de jeton (createEnginePrincipal) fait la même migration sans attendre la réconciliation.
        this.polaris.principals.put("energie-demo~engine-autre", new java.util.LinkedHashSet<>(List.of("t_energie_demo__read")));
        this.catalog.createEnginePrincipal(this.energie, "autre").block();
        assertThat(rolesOf("energie-demo~engine-autre")).containsExactly("t_energie_demo__engine-autre");
    }

    @Test
    @DisplayName("ADR 0113, suite 1 : locataire supprimé — les rôles de ses moteurs disparaissent")
    void deletedTenantDropsItsEngineRoles() {
        this.catalog.prepare();
        this.polaris.putNamespace("t_fantome", Map.of("graal.tenant", "fantome"));
        this.polaris.catalogRoles.put("t_fantome__engine-d1", new java.util.LinkedHashSet<>(engineGrants("t_fantome")));
        this.polaris.principalRoles.put("t_fantome__engine-d1", new java.util.LinkedHashSet<>(List.of("t_fantome__engine-d1")));
        this.polaris.principals.put("fantome~engine-d1", new java.util.LinkedHashSet<>(List.of("t_fantome__engine-d1")));
        this.catalog.reconcile().block();
        assertThat(this.polaris.catalogRoles).doesNotContainKey("t_fantome__engine-d1");
        assertThat(this.polaris.principalRoles).doesNotContainKey("t_fantome__engine-d1");
        assertThat(rolesOf("fantome~engine-d1")).isEmpty();
    }

    @Test
    @DisplayName("un droit retiré dans graal est retiré de Polaris par la réconciliation ; un principal d'un autre locataire perd le rôle ; le cache est vidé")
    void revocation() {
        this.rbac.grant(this.energie, "u-a", "/catalog/read", "/catalog/edit");
        this.rbac.grant(this.energie, "u-b", "/catalog/read");
        this.rbac.grant(this.energie, "job-identity", "/catalog/read");
        projectAs(this.energie, user("energie-demo", "u-a"));
        projectAs(this.energie, user("energie-demo", "u-b"));
        projectAs(this.energie, identity("energie-demo", "job-identity"));
        // Un rôle que graal n'a pas posé : un principal d'un autre locataire, sur le rôle de lecture de celui-ci.
        this.polaris.principals.put("autre-locataire~intrus", new java.util.LinkedHashSet<>(List.of("t_energie_demo__read")));

        this.rbac.revoke(this.energie, "u-a", "/catalog/edit");
        this.rbac.revoke(this.energie, "u-b", "/catalog/read");
        PolarisCatalog.Report r = this.catalog.reconcile().block();

        assertThat(r.grantsRemoved()).isEqualTo(3);
        assertThat(rolesOf("energie-demo~u-a")).containsExactly("t_energie_demo__read");
        assertThat(rolesOf("energie-demo~u-b")).isEmpty();
        assertThat(rolesOf("energie-demo~job-identity")).containsExactly("t_energie_demo__read");
        assertThat(rolesOf("autre-locataire~intrus")).isEmpty();
        // L'usage suivant ne repose pas un rôle retiré (le cache des droits frais a été vidé).
        projectAs(this.energie, user("energie-demo", "u-b"));
        assertThat(rolesOf("energie-demo~u-b")).isEmpty();
    }

    @Test
    @DisplayName("locataire supprimé : ses principaux perdent leurs rôles ; un rôle de catalogue inconnu est NOMMÉ, pas supprimé")
    void deletedTenant() {
        this.catalog.prepare();
        // La propriété ne dit pas « fantome » : le locataire, disparu, se lit dans le NOM ; le namespace n'est pas adopté.
        this.polaris.putNamespace("t_fantome", Map.of("graal.tenant", "autre"));
        for (String right : List.of("read", "edit", "delete")) {
            this.polaris.catalogRoles.put("t_fantome__" + right, new java.util.LinkedHashSet<>());
            this.polaris.principalRoles.put("t_fantome__" + right, new java.util.LinkedHashSet<>(List.of("t_fantome__" + right)));
        }
        this.polaris.principals.put("fantome~u", new java.util.LinkedHashSet<>(List.of("t_fantome__read", "t_fantome__edit")));
        this.polaris.catalogRoles.put("role_manuel", new java.util.LinkedHashSet<>());

        PolarisCatalog.Report r = this.catalog.reconcile().block();

        assertThat(r.failures()).isEmpty();
        assertThat(r.grantsRemoved()).isEqualTo(2);
        assertThat(rolesOf("fantome~u")).isEmpty();
        assertThat(this.polaris.catalogRoles).containsKey("role_manuel");
        assertThat(this.polaris.namespaces.get("t_fantome").path("properties").path("graal.tenant").asString("")).isEqualTo("autre");
    }

    @Test
    @DisplayName("mode rest : Polaris injoignable → 503 nommé (iceberg.polaris), pas une erreur inconnue")
    void unreachablePolarisIsANamedUnavailability() {
        this.catalog.ensureTenantNamespace(this.energie).block();
        this.polaris.tables.put("t_energie_demo.t", "s3://graal-iceberg/t_energie_demo/t/metadata/1.json");
        IcebergTableListing listing = new IcebergTableListing(
                new IcebergCatalogs(new IcebergSettings("", "", "", "graal", "s3://graal-iceberg/", "", "", "us-east-1", "", "", "")), this.catalog);
        this.polaris.close();
        assertThatThrownBy(() -> listing.loadTable(this.energie, "t").block())
                .isInstanceOf(graal.systems.core.ServiceUnavailableException.class).hasMessageContaining("iceberg.polaris");
        assertThatThrownBy(() -> listing.listTables(this.energie, 10).collectList().block())
                .isInstanceOf(graal.systems.core.ServiceUnavailableException.class);
    }

    @Test
    @DisplayName("la base du catalogue ou ses emplacements permis déplacés hors de graal : l'amorce est REFUSÉE, aucun jeton émis")
    void movedBaseBlocksPrepare() {
        this.catalog.prepare();
        ((tools.jackson.databind.node.ObjectNode) this.polaris.catalog.path("properties")).put("default-base-location", "s3://graal-iceberg/ailleurs/");
        PolarisCatalog fresh = catalog(null);
        assertThatThrownBy(fresh::prepare).isInstanceOf(IllegalStateException.class).hasMessageContaining("default-base-location");
        ((tools.jackson.databind.node.ObjectNode) this.polaris.catalog.path("properties")).put("default-base-location", "s3://graal-iceberg/");
        ((tools.jackson.databind.node.ArrayNode) this.polaris.catalog.path("storageConfigInfo").path("allowedLocations")).add("s3://autre-bucket/");
        assertThatThrownBy(fresh::prepare).isInstanceOf(IllegalStateException.class).hasMessageContaining("allowedLocations");
    }

    @Test
    @DisplayName("cache des droits : un droit retiré puis remis puis retiré n'est pas gardé par une entrée encore fraîche")
    void cacheDoesNotKeepARevokedRight() {
        this.rbac.grant(this.energie, "u-a", "/catalog/read");
        projectAs(this.energie, user("energie-demo", "u-a"));
        this.rbac.grant(this.energie, "u-a", "/catalog/edit");
        projectAs(this.energie, user("energie-demo", "u-a"));
        assertThat(rolesOf("energie-demo~u-a")).containsExactlyInAnyOrder("t_energie_demo__read", "t_energie_demo__edit");
        this.rbac.revoke(this.energie, "u-a", "/catalog/edit");
        projectAs(this.energie, user("energie-demo", "u-a"));
        assertThat(rolesOf("energie-demo~u-a")).containsExactly("t_energie_demo__read");
    }

    @Test
    @DisplayName("plus de lecture : les rôles de l'appelant sont retirés tout de suite, sans attendre la réconciliation")
    void revokeCurrentPrincipal() {
        this.rbac.grant(this.energie, "u-a", "/catalog/read", "/catalog/edit");
        projectAs(this.energie, user("energie-demo", "u-a"));
        this.catalog.revokeCurrentPrincipal(this.energie).contextWrite(ReactiveSecurityContextHolder.withAuthentication(user("energie-demo", "u-a"))).block();
        assertThat(rolesOf("energie-demo~u-a")).isEmpty();
        // Un principal jamais projeté : rien n'est créé.
        this.catalog.revokeCurrentPrincipal(this.energie).contextWrite(ReactiveSecurityContextHolder.withAuthentication(user("energie-demo", "inconnu"))).block();
        assertThat(this.polaris.principals).doesNotContainKey("energie-demo~inconnu");
    }

    @Test
    @DisplayName("réconciliation : le locataire se lit dans le NOM du namespace (graal.tenant réécrite est remise) ; un rôle étranger sur un principal de locataire est retiré")
    void tenantFromNameAndForeignPrincipalRoles() {
        this.rbac.grant(this.energie, "u-a", "/catalog/read");
        projectAs(this.energie, user("energie-demo", "u-a"));
        ((tools.jackson.databind.node.ObjectNode) this.polaris.namespaces.get("t_energie_demo").path("properties")).put("graal.tenant", "autre");
        this.polaris.principals.get("energie-demo~u-a").addAll(List.of("service_admin", "t_autre_locataire__read"));
        this.polaris.principalRoles.putIfAbsent("service_admin", new java.util.LinkedHashSet<>());
        this.polaris.principalRoles.putIfAbsent("t_autre_locataire__read", new java.util.LinkedHashSet<>());
        this.polaris.principals.put("energie-demo~sans-droit", new java.util.LinkedHashSet<>(List.of("t_energie_demo__edit")));

        PolarisCatalog.Report r = this.catalog.reconcile().block();

        assertThat(r.failures()).isEmpty();
        assertThat(this.polaris.namespaces.get("t_energie_demo").path("properties").path("graal.tenant").asString("")).isEqualTo("energie-demo");
        assertThat(rolesOf("energie-demo~u-a")).containsExactly("t_energie_demo__read");
        assertThat(rolesOf("energie-demo~sans-droit")).isEmpty();
        assertThat(r.grantsRemoved()).isEqualTo(3);
    }

    @Test
    @DisplayName("l'enregistrement d'ombre : register sans copie ; un écart n'est écrasé qu'à l'étape 4.2 ; puis la réconciliation inverse")
    void registerAndReverse() throws Exception {
        ReplicaTestDatabase db = ReplicaTestDatabase.create("polaris_catalog_test");
        try (Connection c = ReplicaTestDatabase.DRIVER.connect(db.jdbcUrl, credentials(db)); Statement s = c.createStatement()) {
            s.execute("CREATE TABLE iceberg_tables(catalog_name VARCHAR(255) NOT NULL, table_namespace VARCHAR(255) NOT NULL, "
                    + "table_name VARCHAR(255) NOT NULL, metadata_location VARCHAR(1000), previous_metadata_location VARCHAR(1000), "
                    + "iceberg_type VARCHAR(5), PRIMARY KEY (catalog_name, table_namespace, table_name))");
            s.execute("INSERT INTO iceberg_tables VALUES ('graal', 't_energie_demo', 'temperature_quotidienne', 's3://graal-iceberg/t_energie_demo/temperature_quotidienne/metadata/00003-a.metadata.json', null, 'TABLE')");
            s.execute("INSERT INTO iceberg_tables VALUES ('graal', 't_energie_demo', 'preuve_sts', 's3://graal-iceberg/t_energie_demo/preuve_sts/metadata/00001-b.metadata.json', null, 'TABLE')");
            s.execute("INSERT INTO iceberg_tables VALUES ('autre', 't_energie_demo', 'pas_le_catalogue', 's3://x/y.json', null, 'TABLE')");
            // Revue du lot 1, point 12 : un namespace sans locataire existant n'est pas enregistré.
            s.execute("INSERT INTO iceberg_tables VALUES ('graal', 't_fantome', 'x', 's3://graal-iceberg/t_fantome/x/metadata/1.metadata.json', null, 'TABLE')");
        }
        this.catalog = catalog(new IcebergCatalogs(new IcebergSettings(db.jdbcUrl, db.user, db.password, "graal", "s3://graal-iceberg/",
                "", "", "us-east-1", "", "", "")));

        PolarisCatalog.Report first = this.catalog.register(false).block();
        assertThat(first.registered()).isEqualTo(2);
        assertThat(first.failures()).singleElement().asString().contains("t_fantome.x").contains("sans locataire");
        assertThat(this.polaris.namespaces).doesNotContainKey("t_fantome");
        assertThat(this.polaris.namespaces.get("t_energie_demo").path("properties").path("graal.tenant").asString("")).isEqualTo("energie-demo");
        assertThat(this.polaris.tables).containsEntry("t_energie_demo.temperature_quotidienne",
                "s3://graal-iceberg/t_energie_demo/temperature_quotidienne/metadata/00003-a.metadata.json").hasSize(2);
        assertThat(this.catalog.register(false).block().unchanged()).isEqualTo(2);

        // Le JDBC avance (un run écrit encore en mode jdbc) : sans overwrite, l'écart est NOMMÉ, pas écrasé.
        execute(db, "UPDATE iceberg_tables SET metadata_location = 's3://graal-iceberg/t_energie_demo/preuve_sts/metadata/00002-c.metadata.json' WHERE table_name = 'preuve_sts'");
        PolarisCatalog.Report diff = this.catalog.register(false).block();
        assertThat(diff.failures()).anyMatch(f -> f.contains("preuve_sts")).hasSize(2);
        assertThat(this.catalog.register(true).block().updated()).isEqualTo(1);
        assertThat(this.polaris.tables.get("t_energie_demo.preuve_sts")).endsWith("00002-c.metadata.json");

        // Retour arrière, sur de VRAIES métadonnées (la réconciliation inverse les lit et les contrôle).
        execute(db, "DELETE FROM iceberg_tables WHERE catalog_name = 'graal'");
        this.polaris.tables.clear();
        Reel reel = new Reel();
        String p = "s3://graal-iceberg/t_energie_demo/";
        List<String> ok = reel.create("reel", null, p + "reel/data/1.parquet");               // [création, ajout]
        List<String> fuite = reel.create("fuite", null, "s3://graal-iceberg/t_autre/vol.parquet");
        List<String> ailleurs = reel.create("ailleurs", "s3://graal-iceberg/t_autre/ailleurs");
        List<String> nee = reel.create("apres_bascule", null, p + "apres_bascule/data/1.parquet");
        execute(db, "INSERT INTO iceberg_tables VALUES ('graal', 't_energie_demo', 'reel', '" + ok.get(0) + "', null, 'TABLE')");
        execute(db, "INSERT INTO iceberg_tables VALUES ('graal', 't_energie_demo', 'fuite', '" + fuite.get(0) + "', null, 'TABLE')");
        this.polaris.tables.put("t_energie_demo.reel", ok.get(1));
        this.polaris.tables.put("t_energie_demo.fuite", fuite.get(1));
        this.polaris.tables.put("t_energie_demo.ailleurs", ailleurs.get(0));
        this.polaris.tables.put("t_energie_demo.apres_bascule", nee.get(1));
        this.polaris.putNamespace("t_fantome", Map.of("graal.tenant", "fantome"));
        this.polaris.tables.put("t_fantome.x", nee.get(1));
        this.catalog.withFileIO(new org.apache.iceberg.inmemory.InMemoryFileIO());

        PolarisCatalog.Report back = this.catalog.reverse().block();
        assertThat(back.updated()).isEqualTo(1);
        assertThat(back.registered()).isEqualTo(1);
        // Revue du lot 1, point 2 : un fichier de données hors du préfixe dans un snapshot d'après la bascule,
        // une table placée chez un autre locataire, un namespace sans locataire — en échec, jamais écrits.
        assertThat(back.failures()).hasSize(3)
                .anyMatch(f -> f.startsWith("t_energie_demo.fuite") && f.contains("t_autre/vol.parquet"))
                .anyMatch(f -> f.startsWith("t_energie_demo.ailleurs") && f.contains("outside"))
                .anyMatch(f -> f.startsWith("t_fantome") && f.contains("sans locataire"));
        Map<String, String[]> rows = rows(db);
        assertThat(rows.get("reel")).containsExactly(ok.get(1), ok.get(0));
        assertThat(rows.get("fuite")[0]).isEqualTo(fuite.get(0));
        assertThat(rows).doesNotContainKeys("ailleurs", "x").containsKey("apres_bascule");
        assertThat(rows.get("apres_bascule")[0]).isEqualTo(nee.get(1));
        PolarisCatalog.Report again = this.catalog.reverse().block();
        assertThat(again.unchanged()).isEqualTo(2);
        assertThat(again.registered() + again.updated()).isZero();

        // Sans route : la passe périodique joue les tables selon les DRAPEAUX (tables()).
        IcebergCatalogs jdbc = new IcebergCatalogs(new IcebergSettings(db.jdbcUrl, db.user, db.password, "graal", "s3://graal-iceberg/",
                "", "", "us-east-1", "", "", ""));
        this.polaris.namespaces.remove("t_fantome");
        this.polaris.tables.remove("t_fantome.x");
        this.polaris.tables.remove("t_energie_demo.ailleurs");
        this.polaris.tables.put("t_energie_demo.fuite", fuite.get(0));
        String reel2 = reel.append("reel", p + "reel/data/2.parquet");
        this.polaris.tables.put("t_energie_demo.reel", reel2);
        // Aucun drapeau : rien.
        PolarisCatalog.Report idle = flagged(jdbc, PolarisSettings.Mode.JDBC, false, false, false).tables().block();
        assertThat(idle.registered() + idle.updated() + idle.unchanged()).isZero();
        // Étape 2 (enregistrement d'ombre, façade ouverte) : l'écart est NOMMÉ, Polaris n'est pas écrasé.
        assertThat(flagged(jdbc, PolarisSettings.Mode.JDBC, true, false, false).tables().block().failures())
                .singleElement().asString().contains("t_energie_demo.reel");
        assertThat(this.polaris.tables.get("t_energie_demo.reel")).isEqualTo(reel2);
        // Retour arrière : reverse l'emporte sur l'enregistrement d'ombre — le JDBC reçoit reel2.
        assertThat(flagged(jdbc, PolarisSettings.Mode.JDBC, true, false, true).tables().block().updated()).isEqualTo(1);
        assertThat(rows(db).get("reel")[0]).isEqualTo(reel2);
        // Étape 4.2 (façade gelée) : le JDBC est la vérité, Polaris est ÉCRASÉ.
        this.polaris.tables.put("t_energie_demo.reel", ok.get(0));
        assertThat(flagged(jdbc, PolarisSettings.Mode.JDBC, true, true, false).tables().block().updated()).isEqualTo(1);
        assertThat(this.polaris.tables.get("t_energie_demo.reel")).isEqualTo(reel2);
        // Mode rest : Polaris est maître, la passe ne touche aucune table quels que soient les drapeaux.
        PolarisCatalog.Report rest = flagged(jdbc, PolarisSettings.Mode.REST, true, true, false).tables().block();
        assertThat(rest.registered() + rest.updated() + rest.unchanged()).isZero();
        assertThat(rest.failures()).isEmpty();
    }

    private PolarisCatalog flagged(IcebergCatalogs jdbc, PolarisSettings.Mode mode, boolean shadow, boolean frozen, boolean reverse) {
        return catalog(jdbc, flags(mode, shadow, frozen, reverse)).withFileIO(new org.apache.iceberg.inmemory.InMemoryFileIO());
    }

    /** De VRAIES tables Iceberg (métadonnées, manifestes) dans le FileIO en mémoire, sous s3://graal-iceberg/t_energie_demo/. */
    static final class Reel {
        private final org.apache.iceberg.inmemory.InMemoryCatalog catalog = new org.apache.iceberg.inmemory.InMemoryCatalog();
        private final Map<String, org.apache.iceberg.Table> tables = new HashMap<>();

        Reel() {
            this.catalog.initialize("reel", Map.of(org.apache.iceberg.CatalogProperties.WAREHOUSE_LOCATION, "s3://graal-iceberg"));
            this.catalog.createNamespace(org.apache.iceberg.catalog.Namespace.of("t_energie_demo"));
        }

        /** La table créée (à {@code location} si non nul), puis un ajout par fichier : un metadata.json par version. */
        List<String> create(String name, String location, String... files) {
            org.apache.iceberg.Schema schema = new org.apache.iceberg.Schema(
                    org.apache.iceberg.types.Types.NestedField.optional(1, "x", org.apache.iceberg.types.Types.LongType.get()));
            org.apache.iceberg.catalog.Catalog.TableBuilder b = this.catalog.buildTable(
                    org.apache.iceberg.catalog.TableIdentifier.of("t_energie_demo", name), schema);
            if (location != null) {
                b = b.withLocation(location);
            }
            org.apache.iceberg.Table t = b.create();
            this.tables.put(name, t);
            List<String> out = new ArrayList<>(List.of(meta(t)));
            for (String f : files) {
                out.add(append(name, f));
            }
            return out;
        }

        String append(String name, String file) {
            org.apache.iceberg.Table t = this.tables.get(name);
            t.newAppend().appendFile(org.apache.iceberg.DataFiles.builder(org.apache.iceberg.PartitionSpec.unpartitioned())
                    .withPath(file).withFileSizeInBytes(10).withRecordCount(1).withFormat(org.apache.iceberg.FileFormat.PARQUET).build()).commit();
            return meta(t);
        }

        private static String meta(org.apache.iceberg.Table t) {
            return ((org.apache.iceberg.HasTableOperations) t).operations().current().metadataFileLocation();
        }
    }

    @Test
    @DisplayName("le catalogue de graal lit Polaris en mode rest : colonnes par le SchemaParser d'Iceberg, dernier instantané")
    void listingFromPolaris() {
        this.catalog.ensureTenantNamespace(this.energie).block();
        this.polaris.tables.put("t_energie_demo.temperature_quotidienne", "s3://graal-iceberg/t_energie_demo/t/metadata/1.json");
        IcebergTableListing listing = new IcebergTableListing(
                new IcebergCatalogs(new IcebergSettings("", "", "", "graal", "s3://graal-iceberg/", "", "", "us-east-1", "", "", "")), this.catalog);
        List<graal.systems.core.catalog.EngineTable> tables = listing.listTables(this.energie, 10).collectList().block();
        assertThat(tables).singleElement().satisfies(t -> {
            assertThat(t.namespace()).isEqualTo("t_energie_demo");
            assertThat(t.name()).isEqualTo("temperature_quotidienne");
            assertThat(t.columns()).singleElement().satisfies(c -> {
                assertThat(c.type()).isEqualTo("date");
                assertThat(c.fieldId()).isEqualTo(1);
                assertThat(c.required()).isTrue();
            });
            assertThat(t.snapshotId()).isEqualTo(7L);
            assertThat(t.snapshotAt()).isEqualTo(java.time.Instant.ofEpochMilli(1_760_000_000_000L));
            assertThat(t.metadataLocation()).isEqualTo("s3://graal-iceberg/t_energie_demo/t/metadata/1.json");
        });
        // la borne de la synchronisation (MAX_TABLES + 1) s'applique aussi à Polaris
        this.polaris.tables.put("t_energie_demo.consommation", "s3://graal-iceberg/t_energie_demo/c/metadata/1.json");
        assertThat(listing.listTables(this.energie, 1).collectList().block()).hasSize(1);
        assertThat(listing.listTables(this.energie, 10).collectList().block()).hasSize(2);
    }

    @Test
    @DisplayName("mode rest : fiche, historique et statistiques lus dans la table que Polaris pointe ; ni table ni manifeste hors du préfixe du locataire")
    void singleTableFromPolaris() throws Exception {
        this.catalog.ensureTenantNamespace(this.energie).block();
        this.catalog.withFileIO(new org.apache.iceberg.inmemory.InMemoryFileIO());
        IcebergTableListing listing = new IcebergTableListing(
                new IcebergCatalogs(new IcebergSettings("", "", "", "graal", "s3://graal-iceberg/", "", "", "us-east-1", "", "", "")), this.catalog);
        Reel reel = new Reel();
        String p = "s3://graal-iceberg/t_energie_demo/";
        List<String> ok = reel.create("reel", null, p + "reel/data/1.parquet", p + "reel/data/2.parquet");
        this.polaris.tables.put("t_energie_demo.reel", ok.get(2));

        graal.systems.core.catalog.EngineTable t = listing.loadTable(this.energie, "reel").block();
        assertThat(t.metadataLocation()).isEqualTo(ok.get(2));
        assertThat(t.columns()).singleElement().satisfies(c -> assertThat(c.name()).isEqualTo("x"));
        assertThat(listing.snapshots(this.energie, "reel", 10).collectList().block()).hasSize(2)
                .first().satisfies(s -> assertThat(s.current()).isTrue());
        assertThat(listing.statistics(this.energie, "reel").block().recordCount()).isEqualTo(2L);
        assertThat(listing.loadTable(this.energie, "absente").blockOptional()).isEmpty();

        // Un commit passé par Polaris pointe le manifeste d'un AUTRE locataire : ses bornes ne sont jamais relues.
        org.apache.iceberg.io.OutputFile out = new org.apache.iceberg.inmemory.InMemoryFileIO()
                .newOutputFile("s3://graal-iceberg/t_autre/vol/metadata/" + java.util.UUID.randomUUID() + "-m0.avro");
        org.apache.iceberg.ManifestWriter<org.apache.iceberg.DataFile> writer =
                org.apache.iceberg.ManifestFiles.write(2, org.apache.iceberg.PartitionSpec.unpartitioned(), out, null);
        writer.add(org.apache.iceberg.DataFiles.builder(org.apache.iceberg.PartitionSpec.unpartitioned())
                .withPath("s3://graal-iceberg/t_autre/vol/data/1.parquet").withFileSizeInBytes(10).withRecordCount(1)
                .withFormat(org.apache.iceberg.FileFormat.PARQUET).build());
        writer.close();
        reel.create("vol", null);
        org.apache.iceberg.Table vol = reel.tables.get("vol");
        vol.newAppend().appendManifest(writer.toManifestFile()).commit();
        this.polaris.tables.put("t_energie_demo.vol", Reel.meta(vol));
        assertThat(listing.loadTable(this.energie, "vol").block()).isNotNull();
        assertThatThrownBy(() -> listing.statistics(this.energie, "vol").block())
                .isInstanceOf(org.apache.iceberg.exceptions.ForbiddenException.class).hasMessageContaining("t_autre/vol/metadata/");

        // Une table placée chez un autre locataire : refusée dès la lecture de ses métadonnées.
        List<String> ailleurs = reel.create("ailleurs", "s3://graal-iceberg/t_autre/ailleurs");
        this.polaris.tables.put("t_energie_demo.ailleurs", ailleurs.get(0));
        assertThatThrownBy(() -> listing.loadTable(this.energie, "ailleurs").block())
                .isInstanceOf(org.apache.iceberg.exceptions.ForbiddenException.class).hasMessageContaining("t_autre/ailleurs");

        // Une LISTE de manifestes chez un autre locataire : le commit l'y a écrite (write.metadata.path), puis la
        // propriété a été retirée — les métadonnées sont revenues sous le préfixe, pas l'instantané courant.
        reel.create("liste", null, p + "liste/data/1.parquet");
        org.apache.iceberg.Table liste = reel.tables.get("liste");
        liste.updateProperties().set("write.metadata.path", "s3://graal-iceberg/t_autre/liste/metadata").commit();
        liste.newRowDelta().addDeletes(org.apache.iceberg.FileMetadata.deleteFileBuilder(org.apache.iceberg.PartitionSpec.unpartitioned())
                .ofPositionDeletes().withPath(p + "liste/data/1-deletes.parquet").withFileSizeInBytes(10).withRecordCount(1)
                .withFormat(org.apache.iceberg.FileFormat.PARQUET).build()).commit();
        liste.updateProperties().remove("write.metadata.path").commit();
        String foreignList = liste.currentSnapshot().manifestListLocation();
        assertThat(foreignList).startsWith("s3://graal-iceberg/t_autre/");
        assertThat(Reel.meta(liste)).startsWith(p);
        this.polaris.tables.put("t_energie_demo.liste", Reel.meta(liste));
        assertThat(listing.loadTable(this.energie, "liste").block()).isNotNull();
        assertThatThrownBy(() -> listing.statistics(this.energie, "liste").block())
                .isInstanceOf(org.apache.iceberg.exceptions.ForbiddenException.class).hasMessageContaining(foreignList);

        // Un manifeste de SUPPRESSIONS chez un autre locataire, porté par une liste sous le préfixe (ajout suivant).
        liste.newAppend().appendFile(org.apache.iceberg.DataFiles.builder(org.apache.iceberg.PartitionSpec.unpartitioned())
                .withPath(p + "liste/data/2.parquet").withFileSizeInBytes(10).withRecordCount(1)
                .withFormat(org.apache.iceberg.FileFormat.PARQUET).build()).commit();
        assertThat(liste.currentSnapshot().manifestListLocation()).startsWith(p);
        List<org.apache.iceberg.ManifestFile> deletes = liste.currentSnapshot().deleteManifests(liste.io());
        assertThat(deletes).singleElement().satisfies(m -> assertThat(m.path()).startsWith("s3://graal-iceberg/t_autre/"));
        this.polaris.tables.put("t_energie_demo.liste", Reel.meta(liste));
        assertThatThrownBy(() -> listing.statistics(this.energie, "liste").block())
                .isInstanceOf(org.apache.iceberg.exceptions.ForbiddenException.class).hasMessageContaining(deletes.get(0).path());

        // s3a:// : la même adresse que s3://, sous le préfixe comme ailleurs.
        reel.create("en_s3a", "s3a://graal-iceberg/t_energie_demo/en_s3a", "s3a://graal-iceberg/t_energie_demo/en_s3a/data/1.parquet");
        this.polaris.tables.put("t_energie_demo.en_s3a", Reel.meta(reel.tables.get("en_s3a")));
        assertThat(listing.statistics(this.energie, "en_s3a").block().recordCount()).isEqualTo(1L);
        List<String> s3aAilleurs = reel.create("s3a_ailleurs", "s3a://graal-iceberg/t_autre/s3a_ailleurs");
        this.polaris.tables.put("t_energie_demo.s3a_ailleurs", s3aAilleurs.get(0));
        assertThatThrownBy(() -> listing.loadTable(this.energie, "s3a_ailleurs").block())
                .isInstanceOf(org.apache.iceberg.exceptions.ForbiddenException.class).hasMessageContaining("t_autre/s3a_ailleurs");

        // Préfixe d'un AUTRE locataire dont le nom prolonge le sien : t_energie n'est pas t_energie_demo.
        Tenant court = tenant("energie");
        this.catalog.ensureTenantNamespace(court).block();
        this.polaris.tables.put("t_energie.reel", ok.get(2));
        assertThatThrownBy(() -> listing.loadTable(court, "reel").block())
                .isInstanceOf(org.apache.iceberg.exceptions.ForbiddenException.class).hasMessageContaining("outside of s3://graal-iceberg/t_energie/");
    }

    @Test
    @DisplayName("mode rest : statistiques refusées au-delà des bornes de la façade (taille de la liste, nombre de manifestes), refus gardé en cache")
    void manifestBounds() {
        this.catalog.ensureTenantNamespace(this.energie).block();
        this.catalog.withFileIO(new org.apache.iceberg.inmemory.InMemoryFileIO());
        IcebergTableListing listing = new IcebergTableListing(
                new IcebergCatalogs(new IcebergSettings("", "", "", "graal", "s3://graal-iceberg/", "", "", "us-east-1", "", "", "")), this.catalog);
        Reel reel = new Reel();
        String p = "s3://graal-iceberg/t_energie_demo/";
        List<String> deux = reel.create("deux", null, p + "deux/data/1.parquet", p + "deux/data/2.parquet"); // deux manifestes
        this.polaris.tables.put("t_energie_demo.deux", deux.get(2));
        List<String> une = reel.create("une", null, p + "une/data/1.parquet");
        this.polaris.tables.put("t_energie_demo.une", une.get(1));

        this.catalog.maxManifests = 1;
        assertThatThrownBy(() -> listing.statistics(this.energie, "deux").block())
                .isInstanceOf(org.apache.iceberg.exceptions.BadRequestException.class).hasMessageContaining("2 manifests, at most 1");
        this.catalog.maxManifests = IcebergRestHandler.MAX_MANIFESTS_PER_COMMIT;
        // le même instantané reste refusé sans relire sa liste : le refus est en cache
        assertThatThrownBy(() -> listing.statistics(this.energie, "deux").block())
                .isInstanceOf(org.apache.iceberg.exceptions.BadRequestException.class).hasMessageContaining("2 manifests, at most 1");

        // la taille de la liste est lue AVANT elle
        this.catalog.maxManifestListBytes = 1;
        assertThatThrownBy(() -> listing.statistics(this.energie, "une").block())
                .isInstanceOf(org.apache.iceberg.exceptions.BadRequestException.class).hasMessageContaining("manifest list of");
        this.catalog.maxManifestListBytes = PolarisCatalog.MAX_MANIFEST_LIST_BYTES;

        // un nouvel instantané (nouvelle clé) est recontrôlé, dans les bornes par défaut
        reel.append("deux", p + "deux/data/3.parquet");
        this.polaris.tables.put("t_energie_demo.deux", Reel.meta(reel.tables.get("deux")));
        assertThat(listing.statistics(this.energie, "deux").block().recordCount()).isEqualTo(3L);
    }

    @Test
    @DisplayName("une réponse loadTable illisible du catalogue REST reste une table (sans colonnes), jamais une table disparue")
    void unreadableRestTableIsKept() {
        tools.jackson.databind.node.ObjectNode response = tools.jackson.databind.node.JsonNodeFactory.instance.objectNode()
                .put("graal-table-name", "abimee");
        response.putObject("metadata").putArray("schemas").addObject().put("schema-id", 0).put("type", "pas-une-struct");
        graal.systems.core.catalog.EngineTable t = IcebergTableListing.fromRestCatalog("t_energie_demo", response);
        assertThat(t.name()).isEqualTo("abimee");
        assertThat(t.columns()).isNull();
        assertThat(t.metadataLocation()).isNull();
    }

    private static java.util.Properties credentials(ReplicaTestDatabase db) {
        java.util.Properties p = new java.util.Properties();
        p.setProperty("user", db.user);
        p.setProperty("password", db.password);
        return p;
    }

    private static void execute(ReplicaTestDatabase db, String sql) throws Exception {
        try (Connection c = ReplicaTestDatabase.DRIVER.connect(db.jdbcUrl, credentials(db)); Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }

    private static Map<String, String[]> rows(ReplicaTestDatabase db) throws Exception {
        Map<String, String[]> out = new HashMap<>();
        try (Connection c = ReplicaTestDatabase.DRIVER.connect(db.jdbcUrl, credentials(db)); Statement s = c.createStatement();
             java.sql.ResultSet rs = s.executeQuery("select table_name, metadata_location, previous_metadata_location from iceberg_tables where catalog_name = 'graal'")) {
            while (rs.next()) {
                out.put(rs.getString(1), new String[]{rs.getString(2), rs.getString(3)});
            }
        }
        return out;
    }

    /** Affectations en mémoire, au LOCATAIRE (comme les rôles Catalog Reader/Contributor/Owner). */
    static final class InMemoryRbac extends AbstractRbacService {
        private final Map<String, List<String>> permissions = new HashMap<>();

        void grant(Tenant tenant, String principal, String... permissions) {
            this.permissions.computeIfAbsent(tenant.getId() + "|" + principal, k -> new ArrayList<>()).addAll(List.of(permissions));
        }

        void revoke(Tenant tenant, String principal, String permission) {
            this.permissions.getOrDefault(tenant.getId() + "|" + principal, new ArrayList<>()).remove(permission);
        }

        @Override
        public Mono<Boolean> hasPermission(Tenant tenant, Scope scope, String principalType, String principalId) {
            return Mono.just(checkPermissions(scope.getPermission(), this.permissions.getOrDefault(tenant.getId() + "|" + principalId, List.of())));
        }

        @Override
        public Mono<Void> assign(Tenant tenant, String roleId, String principalType, String principalId, String resourceType, String resourceId) {
            return Mono.empty();
        }

        @Override
        protected Flux<String> groupsOf(Tenant tenant, String userId) {
            return Flux.empty();
        }
    }

}
