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
 * What graal-api holds in Polaris (ADR 0087), against an in-memory Polaris ({@link FakePolaris}):
 * S3 catalog with STS without a key or override, platform grants, namespace and roles per tenant,
 * PROJECTION of RBAC (written on use, REMOVED by reconciliation when the permission disappears in graal,
 * or when nobody should have set it), registration without copy and reverse reconciliation on a real
 * PostgreSQL (the JDBC catalog).
 */
class PolarisCatalogTest {

    private FakePolaris polaris;
    private IcebergOidcIssuer issuer;
    private InMemoryRbac rbac;
    private PolarisCatalog catalog;
    private final Tenant energy = tenant("energie-demo");
    private final Tenant another = tenant("other-tenant");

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

    /** The switchover flags (ADR 0084 §5), the rest like {@link #settings}. */
    PolarisSettings flags(PolarisSettings.Mode mode, boolean shadowRegister, boolean facadeFrozen, boolean reverse) {
        PolarisSettings b = settings(this.polaris.url(), mode);
        return new PolarisSettings(mode, b.url(), b.catalog(), b.realm(), shadowRegister, b.reconcileEvery(), b.storage(), facadeFrozen, reverse);
    }

    PolarisCatalog catalog(IcebergCatalogs jdbc, PolarisSettings s) {
        TenantManagerInputPort tenants = new TenantManagerInputPort() {
            @Override
            public Mono<Tenant> findTenantById(String id) {
                // "fantome": a DELETED tenant (or one that never existed).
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

    /** The principal roles of a Polaris principal. */
    List<String> rolesOf(String principal) {
        return new ArrayList<>(this.polaris.principals.getOrDefault(principal, java.util.Set.of()));
    }

    @Test
    @DisplayName("bootstrap: INTERNAL catalog at the root of the bucket, S3 with STS without a key, kmsUnavailable, purge on DROP DISABLED (ADR 0117); Trino: one role, one permission")
    void prepare() {
        this.catalog.prepare();
        this.catalog.prepare();
        assertThat(this.polaris.calls.stream().filter(c -> c.equals("POST " + FakePolaris.M + "/catalogs"))).hasSize(1);
        JsonNode c = this.polaris.catalog;
        assertThat(c.path("type").asString("")).isEqualTo("INTERNAL");
        assertThat(c.path("properties").path("default-base-location").asString("")).isEqualTo("s3://graal-iceberg/");
        // ADR 0117 (#446): Polaris never purges; graal-api erases the files itself, at a capped rate.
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
        // Polaris takes the S3 keys from ITS environment: none goes into the request.
        assertThat(c.toString()).doesNotContain("AK-POLARIS").doesNotContain("SK-POLARIS");
        assertThat(this.polaris.catalogRoles.get("graal_trino")).containsExactly(FakePolaris.grant("catalog", "", "CATALOG_MANAGE_CONTENT"));
        assertThat(this.polaris.principalRoles.get("graal_trino")).containsExactly("graal_trino");
        assertThat(rolesOf("trino-catalog")).containsExactly("graal_trino");
    }

    @Test
    @DisplayName("an existing catalog: properties not on the allowlist removed (historical aliases included), permissions set outside graal removed")
    void driftIsRepaired() {
        this.catalog.prepare();
        ((tools.jackson.databind.node.ObjectNode) this.polaris.catalog.path("properties"))
                .put("polaris.config.allow.unstructured.table.location", "true").put("polaris.config.drop-with-purge.enabled", "true")
                // Historical alias without prefix (FeatureConfiguration#legacyCatalogConfig of Polaris 1.8.0).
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
        // Reset to false: a purge by Polaris would reopen #446 for all tenants.
        assertThat(props.path("polaris.config.drop-with-purge.enabled").asString("")).isEqualTo("false");
        assertThat(props.path("default-base-location").asString("")).isEqualTo("s3://graal-iceberg/");
        assertThat(this.polaris.catalogRoles.get("graal_trino")).containsExactly(FakePolaris.grant("catalog", "", "CATALOG_MANAGE_CONTENT"));
        assertThat(this.polaris.principalRoles.get("graal_trino")).containsExactly("graal_trino");
        assertThat(rolesOf("trino-catalog")).containsExactly("graal_trino");
    }

    @Test
    @DisplayName("tenant namespace: t_<id>, location computed under the base (takeover without copy), graal.tenant, three roles with the exact permissions")
    void tenantNamespace() {
        String ns = this.catalog.ensureTenantNamespace(this.energy).block();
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
        // No management permission, no writing of namespace properties (graal.tenant), no namespace deletion
        // and no VIEW (security review of the Polaris lot, item 1: a redefined view would bypass the EXPLAIN check).
        assertThat(this.polaris.catalogRoles.entrySet().stream().filter(e -> e.getKey().startsWith("t_")).flatMap(e -> e.getValue().stream()))
                .noneMatch(g -> g.contains("MANAGE") || g.contains("NAMESPACE_WRITE_PROPERTIES") || g.contains("NAMESPACE_DROP")
                        || g.contains("FULL_METADATA") || g.contains("VIEW_"));
        for (String r : List.of("t_energie_demo__read", "t_energie_demo__edit", "t_energie_demo__delete")) {
            assertThat(this.polaris.principalRoles.get(r)).containsExactly(r);
        }
        assertThat(this.catalog.ensureTenantNamespace(this.energy).block()).isEqualTo(ns);
    }

    @Test
    @DisplayName("projection: Reader → read, Contributor → read+edit, Owner → +delete, without permission → no role; subject <tenant>~<id>")
    void projection() {
        this.rbac.grant(this.energy, "u-reader", "/catalog/read");
        this.rbac.grant(this.energy, "u-contrib", "/catalog/read", "/catalog/edit", "/catalog/create", "/catalog/admin");
        this.rbac.grant(this.energy, "u-owner", "/catalog/read", "/catalog/edit", "/catalog/delete");
        assertThat(projectAs(this.energy, user("energie-demo", "u-reader"))).isEqualTo("energie-demo~u-reader");
        projectAs(this.energy, user("energie-demo", "u-contrib"));
        projectAs(this.energy, user("energie-demo", "u-owner"));
        projectAs(this.energy, user("energie-demo", "u-without-rights"));
        assertThat(rolesOf("energie-demo~u-reader")).containsExactly("t_energie_demo__read");
        assertThat(rolesOf("energie-demo~u-contrib")).containsExactlyInAnyOrder("t_energie_demo__read", "t_energie_demo__edit");
        assertThat(rolesOf("energie-demo~u-owner")).containsExactlyInAnyOrder("t_energie_demo__read", "t_energie_demo__edit", "t_energie_demo__delete");
        assertThat(rolesOf("energie-demo~u-without-rights")).isEmpty();
        // An id that contains the separator never becomes a principal (it would usurp another tenant).
        assertThatThrownBy(() -> projectAs(this.energy, user("energie-demo", "other~x")))
                .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    }

    /** The "type|path|privilege" grants expected from an engine's role on {@code ns}. */
    static java.util.Set<String> engineGrants(String ns) {
        java.util.Set<String> out = new java.util.LinkedHashSet<>();
        for (String p : List.of("NAMESPACE_LIST", "NAMESPACE_READ_PROPERTIES", "TABLE_READ_DATA", "TABLE_CREATE", "TABLE_WRITE_DATA", "TABLE_DROP")) {
            out.add(FakePolaris.grant("namespace", ns, p));
        }
        return out;
    }

    @Test
    @DisplayName("ADR 0113, follow-up 1: the engine has ITS OWN role — read, create, write, TABLE_DROP on ITS space only; no shared role; deleted with the warehouse; reconciliation leaves it")
    void enginePrincipal() {
        this.catalog.createEnginePrincipal(this.energy, "dwh1").block();
        String principal = "energie-demo~" + PolarisCatalog.enginePrincipalId("dwh1");
        String role = "t_energie_demo__engine-dwh1";
        // Its only principal role: its own; none of the roles shared with graal tokens.
        assertThat(rolesOf(principal)).containsExactly(role);
        // Its principal role carries its only catalog role, with the EXACT grants, all on t_energie_demo.
        assertThat(this.polaris.principalRoles.get(role)).containsExactly(role);
        assertThat(this.polaris.catalogRoles.get(role)).containsExactlyInAnyOrderElementsOf(engineGrants("t_energie_demo"))
                .allMatch(g -> g.startsWith("namespace|t_energie_demo|"))
                .noneMatch(g -> g.contains("CATALOG_") || g.contains("NAMESPACE_CREATE") || g.contains("NAMESPACE_DROP")
                        || g.contains("WRITE_PROPERTIES") || g.contains("MANAGE"));
        // The shared roles keep their grants: no TABLE_DROP entered __edit.
        assertThat(this.polaris.catalogRoles.get("t_energie_demo__edit")).noneMatch(g -> g.endsWith("TABLE_DROP"));
        // Idempotent: replayed (cache emptied), nothing changes; an extra grant set by hand is removed.
        this.polaris.catalogRoles.get(role).add(FakePolaris.grant("catalog", "", "CATALOG_MANAGE_CONTENT"));
        this.polaris.catalogRoles.get(role).add(FakePolaris.grant("namespace", "t_other_tenant", "TABLE_READ_DATA"));
        PolarisCatalog fresh = catalog(null);
        fresh.createEnginePrincipal(this.energy, "dwh1").block();
        fresh.createEnginePrincipal(this.energy, "dwh1").block();
        assertThat(this.polaris.catalogRoles.get(role)).containsExactlyInAnyOrderElementsOf(engineGrants("t_energie_demo"));
        assertThat(rolesOf(principal)).containsExactly(role);

        // A second warehouse has its own principal AND role; an engine of another tenant has nothing at energie.
        this.catalog.createEnginePrincipal(this.energy, "dwh2").block();
        this.catalog.createEnginePrincipal(this.another, "dwh9").block();
        assertThat(this.polaris.principals).containsKeys(principal, "energie-demo~engine-dwh2");
        assertThat(rolesOf("energie-demo~engine-dwh2")).containsExactly("t_energie_demo__engine-dwh2");
        assertThat(rolesOf("other-tenant~engine-dwh9")).containsExactly("t_other_tenant__engine-dwh9")
                .noneMatch(r -> r.startsWith("t_energie_demo"));
        assertThat(this.polaris.catalogRoles.get("t_other_tenant__engine-dwh9")).allMatch(g -> g.startsWith("namespace|t_other_tenant|"));

        // Reconciliation does not remove the role of an engine whose warehouse exists, and does not call it "foreign".
        java.util.Set<String> live = new java.util.HashSet<>(java.util.Set.of("dwh1", "dwh2", "dwh9"));
        this.catalog.setEngineDirectory((t, dwh) -> live.contains(dwh) ? Mono.just(0) : Mono.empty());
        this.catalog.reconcile().block();
        assertThat(rolesOf(principal)).containsExactly(role);
        // An engine role set by hand on another principal is removed from it.
        this.polaris.principals.get("energie-demo~engine-dwh2").add(role);
        this.catalog.reconcile().block();
        assertThat(rolesOf("energie-demo~engine-dwh2")).containsExactly("t_energie_demo__engine-dwh2");
        // ADR 0113 review: the warehouse gone (failed deletion of the principal) → roles emptied, engine role deleted.
        live.remove("dwh2");
        this.catalog.reconcile().block();
        assertThat(rolesOf("energie-demo~engine-dwh2")).isEmpty();
        assertThat(this.polaris.catalogRoles).doesNotContainKey("t_energie_demo__engine-dwh2");
        assertThat(this.polaris.principalRoles).doesNotContainKey("t_energie_demo__engine-dwh2");
        assertThat(rolesOf(principal)).containsExactly(role);
        // Deletion of the warehouse: the principal and its role disappear, the other stays; replayed, no effect.
        this.catalog.deleteEnginePrincipal(this.energy, "dwh1").block();
        assertThat(this.polaris.principals).doesNotContainKey(principal).containsKey("energie-demo~engine-dwh2");
        assertThat(this.polaris.catalogRoles).doesNotContainKey(role);
        assertThat(this.polaris.principalRoles).doesNotContainKey(role);
        this.catalog.deleteEnginePrincipal(this.energy, "dwh1").block();
    }

    @Test
    @DisplayName("ADR 0113, follow-up 1: an engine from BEFORE (shared __read and __edit roles) moves to its own role at reconciliation, without losing the lake in between")
    void anEngineHoldingTheSharedRolesIsMigrated() {
        this.catalog.namespaceBlocking("energie-demo");
        String principal = "energie-demo~engine-old";
        this.polaris.principals.put(principal, new java.util.LinkedHashSet<>(List.of("t_energie_demo__read", "t_energie_demo__edit")));
        this.catalog.setEngineDirectory((t, dwh) -> "old".equals(dwh) ? Mono.just(2) : Mono.empty());
        PolarisCatalog.Report r = this.catalog.reconcile().block();
        assertThat(rolesOf(principal)).containsExactly("t_energie_demo__engine-old");
        assertThat(this.polaris.catalogRoles.get("t_energie_demo__engine-old")).containsExactlyInAnyOrderElementsOf(engineGrants("t_energie_demo"));
        assertThat(r.grantsRemoved()).isEqualTo(2);
        // The token endpoint (createEnginePrincipal) does the same migration without waiting for reconciliation.
        this.polaris.principals.put("energie-demo~engine-other", new java.util.LinkedHashSet<>(List.of("t_energie_demo__read")));
        this.catalog.createEnginePrincipal(this.energy, "other").block();
        assertThat(rolesOf("energie-demo~engine-other")).containsExactly("t_energie_demo__engine-other");
    }

    @Test
    @DisplayName("ADR 0113, follow-up 1: tenant deleted — the roles of its engines disappear")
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
    @DisplayName("a permission removed in graal is removed from Polaris by reconciliation; a principal of another tenant loses the role; the cache is cleared")
    void revocation() {
        this.rbac.grant(this.energy, "u-a", "/catalog/read", "/catalog/edit");
        this.rbac.grant(this.energy, "u-b", "/catalog/read");
        this.rbac.grant(this.energy, "job-identity", "/catalog/read");
        projectAs(this.energy, user("energie-demo", "u-a"));
        projectAs(this.energy, user("energie-demo", "u-b"));
        projectAs(this.energy, identity("energie-demo", "job-identity"));
        // A role that graal did not set: a principal of another tenant, on this one's read role.
        this.polaris.principals.put("other-tenant~intrus", new java.util.LinkedHashSet<>(List.of("t_energie_demo__read")));

        this.rbac.revoke(this.energy, "u-a", "/catalog/edit");
        this.rbac.revoke(this.energy, "u-b", "/catalog/read");
        PolarisCatalog.Report r = this.catalog.reconcile().block();

        assertThat(r.grantsRemoved()).isEqualTo(3);
        assertThat(rolesOf("energie-demo~u-a")).containsExactly("t_energie_demo__read");
        assertThat(rolesOf("energie-demo~u-b")).isEmpty();
        assertThat(rolesOf("energie-demo~job-identity")).containsExactly("t_energie_demo__read");
        assertThat(rolesOf("other-tenant~intrus")).isEmpty();
        // The next use does not set a removed role again (the fresh permissions cache was emptied).
        projectAs(this.energy, user("energie-demo", "u-b"));
        assertThat(rolesOf("energie-demo~u-b")).isEmpty();
    }

    @Test
    @DisplayName("tenant deleted: its principals lose their roles; an unknown catalog role is NAMED, not deleted")
    void deletedTenant() {
        this.catalog.prepare();
        // The property does not say "fantome": the tenant, gone, is read in the NAME; the namespace is not adopted.
        this.polaris.putNamespace("t_fantome", Map.of("graal.tenant", "other"));
        for (String right : List.of("read", "edit", "delete")) {
            this.polaris.catalogRoles.put("t_fantome__" + right, new java.util.LinkedHashSet<>());
            this.polaris.principalRoles.put("t_fantome__" + right, new java.util.LinkedHashSet<>(List.of("t_fantome__" + right)));
        }
        this.polaris.principals.put("fantome~u", new java.util.LinkedHashSet<>(List.of("t_fantome__read", "t_fantome__edit")));
        this.polaris.catalogRoles.put("role_manual", new java.util.LinkedHashSet<>());

        PolarisCatalog.Report r = this.catalog.reconcile().block();

        assertThat(r.failures()).isEmpty();
        assertThat(r.grantsRemoved()).isEqualTo(2);
        assertThat(rolesOf("fantome~u")).isEmpty();
        assertThat(this.polaris.catalogRoles).containsKey("role_manual");
        assertThat(this.polaris.namespaces.get("t_fantome").path("properties").path("graal.tenant").asString("")).isEqualTo("other");
    }

    @Test
    @DisplayName("rest mode: Polaris unreachable → explicit 503 (iceberg.polaris), not an unknown error")
    void unreachablePolarisIsANamedUnavailability() {
        this.catalog.ensureTenantNamespace(this.energy).block();
        this.polaris.tables.put("t_energie_demo.t", "s3://graal-iceberg/t_energie_demo/t/metadata/1.json");
        IcebergTableListing listing = new IcebergTableListing(
                new IcebergCatalogs(new IcebergSettings("", "", "", "graal", "s3://graal-iceberg/", "", "", "us-east-1", "", "", "")), this.catalog);
        this.polaris.close();
        assertThatThrownBy(() -> listing.loadTable(this.energy, "t").block())
                .isInstanceOf(graal.systems.core.ServiceUnavailableException.class).hasMessageContaining("iceberg.polaris");
        assertThatThrownBy(() -> listing.listTables(this.energy, 10).collectList().block())
                .isInstanceOf(graal.systems.core.ServiceUnavailableException.class);
    }

    @Test
    @DisplayName("the catalog base or its allowed locations moved outside graal: the bootstrap is REFUSED, no token issued")
    void movedBaseBlocksPrepare() {
        this.catalog.prepare();
        ((tools.jackson.databind.node.ObjectNode) this.polaris.catalog.path("properties")).put("default-base-location", "s3://graal-iceberg/elsewhere/");
        PolarisCatalog fresh = catalog(null);
        assertThatThrownBy(fresh::prepare).isInstanceOf(IllegalStateException.class).hasMessageContaining("default-base-location");
        ((tools.jackson.databind.node.ObjectNode) this.polaris.catalog.path("properties")).put("default-base-location", "s3://graal-iceberg/");
        ((tools.jackson.databind.node.ArrayNode) this.polaris.catalog.path("storageConfigInfo").path("allowedLocations")).add("s3://other-bucket/");
        assertThatThrownBy(fresh::prepare).isInstanceOf(IllegalStateException.class).hasMessageContaining("allowedLocations");
    }

    @Test
    @DisplayName("permission cache: a permission removed, restored, then removed is not kept by a still fresh entry")
    void cacheDoesNotKeepARevokedRight() {
        this.rbac.grant(this.energy, "u-a", "/catalog/read");
        projectAs(this.energy, user("energie-demo", "u-a"));
        this.rbac.grant(this.energy, "u-a", "/catalog/edit");
        projectAs(this.energy, user("energie-demo", "u-a"));
        assertThat(rolesOf("energie-demo~u-a")).containsExactlyInAnyOrder("t_energie_demo__read", "t_energie_demo__edit");
        this.rbac.revoke(this.energy, "u-a", "/catalog/edit");
        projectAs(this.energy, user("energie-demo", "u-a"));
        assertThat(rolesOf("energie-demo~u-a")).containsExactly("t_energie_demo__read");
    }

    @Test
    @DisplayName("no more read: the caller's roles are removed right away, without waiting for reconciliation")
    void revokeCurrentPrincipal() {
        this.rbac.grant(this.energy, "u-a", "/catalog/read", "/catalog/edit");
        projectAs(this.energy, user("energie-demo", "u-a"));
        this.catalog.revokeCurrentPrincipal(this.energy).contextWrite(ReactiveSecurityContextHolder.withAuthentication(user("energie-demo", "u-a"))).block();
        assertThat(rolesOf("energie-demo~u-a")).isEmpty();
        // A principal never projected: nothing is created.
        this.catalog.revokeCurrentPrincipal(this.energy).contextWrite(ReactiveSecurityContextHolder.withAuthentication(user("energie-demo", "unknown"))).block();
        assertThat(this.polaris.principals).doesNotContainKey("energie-demo~unknown");
    }

    @Test
    @DisplayName("reconciliation: the tenant is read from the NAME of the namespace (a rewritten graal.tenant is restored); a foreign role on a tenant principal is removed")
    void tenantFromNameAndForeignPrincipalRoles() {
        this.rbac.grant(this.energy, "u-a", "/catalog/read");
        projectAs(this.energy, user("energie-demo", "u-a"));
        ((tools.jackson.databind.node.ObjectNode) this.polaris.namespaces.get("t_energie_demo").path("properties")).put("graal.tenant", "other");
        this.polaris.principals.get("energie-demo~u-a").addAll(List.of("service_admin", "t_other_tenant__read"));
        this.polaris.principalRoles.putIfAbsent("service_admin", new java.util.LinkedHashSet<>());
        this.polaris.principalRoles.putIfAbsent("t_other_tenant__read", new java.util.LinkedHashSet<>());
        this.polaris.principals.put("energie-demo~without-rights", new java.util.LinkedHashSet<>(List.of("t_energie_demo__edit")));

        PolarisCatalog.Report r = this.catalog.reconcile().block();

        assertThat(r.failures()).isEmpty();
        assertThat(this.polaris.namespaces.get("t_energie_demo").path("properties").path("graal.tenant").asString("")).isEqualTo("energie-demo");
        assertThat(rolesOf("energie-demo~u-a")).containsExactly("t_energie_demo__read");
        assertThat(rolesOf("energie-demo~without-rights")).isEmpty();
        assertThat(r.grantsRemoved()).isEqualTo(3);
    }

    @Test
    @DisplayName("shadow registration: register without copy; a discrepancy is only overwritten at step 4.2; then the reverse reconciliation")
    void registerAndReverse() throws Exception {
        ReplicaTestDatabase db = ReplicaTestDatabase.create("polaris_catalog_test");
        try (Connection c = ReplicaTestDatabase.DRIVER.connect(db.jdbcUrl, credentials(db)); Statement s = c.createStatement()) {
            s.execute("CREATE TABLE iceberg_tables(catalog_name VARCHAR(255) NOT NULL, table_namespace VARCHAR(255) NOT NULL, "
                    + "table_name VARCHAR(255) NOT NULL, metadata_location VARCHAR(1000), previous_metadata_location VARCHAR(1000), "
                    + "iceberg_type VARCHAR(5), PRIMARY KEY (catalog_name, table_namespace, table_name))");
            s.execute("INSERT INTO iceberg_tables VALUES ('graal', 't_energie_demo', 'temperature_quotidienne', 's3://graal-iceberg/t_energie_demo/temperature_quotidienne/metadata/00003-a.metadata.json', null, 'TABLE')");
            s.execute("INSERT INTO iceberg_tables VALUES ('graal', 't_energie_demo', 'proof_sts', 's3://graal-iceberg/t_energie_demo/proof_sts/metadata/00001-b.metadata.json', null, 'TABLE')");
            s.execute("INSERT INTO iceberg_tables VALUES ('other', 't_energie_demo', 'not_the_catalogue', 's3://x/y.json', null, 'TABLE')");
            // Review of lot 1, item 12: a namespace without an existing tenant is not registered.
            s.execute("INSERT INTO iceberg_tables VALUES ('graal', 't_fantome', 'x', 's3://graal-iceberg/t_fantome/x/metadata/1.metadata.json', null, 'TABLE')");
        }
        this.catalog = catalog(new IcebergCatalogs(new IcebergSettings(db.jdbcUrl, db.user, db.password, "graal", "s3://graal-iceberg/",
                "", "", "us-east-1", "", "", "")));

        PolarisCatalog.Report first = this.catalog.register(false).block();
        assertThat(first.registered()).isEqualTo(2);
        assertThat(first.failures()).singleElement().asString().contains("t_fantome.x").contains("with no existing tenant");
        assertThat(this.polaris.namespaces).doesNotContainKey("t_fantome");
        assertThat(this.polaris.namespaces.get("t_energie_demo").path("properties").path("graal.tenant").asString("")).isEqualTo("energie-demo");
        assertThat(this.polaris.tables).containsEntry("t_energie_demo.temperature_quotidienne",
                "s3://graal-iceberg/t_energie_demo/temperature_quotidienne/metadata/00003-a.metadata.json").hasSize(2);
        assertThat(this.catalog.register(false).block().unchanged()).isEqualTo(2);

        // JDBC is ahead (a run still writes in jdbc mode): without overwrite, the gap is NAMED, not overwritten.
        execute(db, "UPDATE iceberg_tables SET metadata_location = 's3://graal-iceberg/t_energie_demo/proof_sts/metadata/00002-c.metadata.json' WHERE table_name = 'proof_sts'");
        PolarisCatalog.Report diff = this.catalog.register(false).block();
        assertThat(diff.failures()).anyMatch(f -> f.contains("proof_sts")).hasSize(2);
        assertThat(this.catalog.register(true).block().updated()).isEqualTo(1);
        assertThat(this.polaris.tables.get("t_energie_demo.proof_sts")).endsWith("00002-c.metadata.json");

        // Rollback, on REAL metadata (reverse reconciliation reads and checks them).
        execute(db, "DELETE FROM iceberg_tables WHERE catalog_name = 'graal'");
        this.polaris.tables.clear();
        Reel reel = new Reel();
        String p = "s3://graal-iceberg/t_energie_demo/";
        List<String> ok = reel.create("reel", null, p + "reel/data/1.parquet");               // [creation, append]
        List<String> leak = reel.create("leak", null, "s3://graal-iceberg/t_other/vol.parquet");
        List<String> elsewhere = reel.create("elsewhere", "s3://graal-iceberg/t_other/elsewhere");
        List<String> nee = reel.create("after_switchover", null, p + "after_switchover/data/1.parquet");
        execute(db, "INSERT INTO iceberg_tables VALUES ('graal', 't_energie_demo', 'reel', '" + ok.get(0) + "', null, 'TABLE')");
        execute(db, "INSERT INTO iceberg_tables VALUES ('graal', 't_energie_demo', 'leak', '" + leak.get(0) + "', null, 'TABLE')");
        this.polaris.tables.put("t_energie_demo.reel", ok.get(1));
        this.polaris.tables.put("t_energie_demo.leak", leak.get(1));
        this.polaris.tables.put("t_energie_demo.elsewhere", elsewhere.get(0));
        this.polaris.tables.put("t_energie_demo.after_switchover", nee.get(1));
        this.polaris.putNamespace("t_fantome", Map.of("graal.tenant", "fantome"));
        this.polaris.tables.put("t_fantome.x", nee.get(1));
        this.catalog.withFileIO(new org.apache.iceberg.inmemory.InMemoryFileIO());

        PolarisCatalog.Report back = this.catalog.reverse().block();
        assertThat(back.updated()).isEqualTo(1);
        assertThat(back.registered()).isEqualTo(1);
        // Review of lot 1, item 2: a data file outside the prefix in a snapshot from after the switchover,
        // a table placed at another tenant, a namespace without a tenant — failed, never written.
        assertThat(back.failures()).hasSize(3)
                .anyMatch(f -> f.startsWith("t_energie_demo.leak") && f.contains("t_other/vol.parquet"))
                .anyMatch(f -> f.startsWith("t_energie_demo.elsewhere") && f.contains("outside"))
                .anyMatch(f -> f.startsWith("t_fantome") && f.contains("with no existing tenant"));
        Map<String, String[]> rows = rows(db);
        assertThat(rows.get("reel")).containsExactly(ok.get(1), ok.get(0));
        assertThat(rows.get("leak")[0]).isEqualTo(leak.get(0));
        assertThat(rows).doesNotContainKeys("elsewhere", "x").containsKey("after_switchover");
        assertThat(rows.get("after_switchover")[0]).isEqualTo(nee.get(1));
        PolarisCatalog.Report again = this.catalog.reverse().block();
        assertThat(again.unchanged()).isEqualTo(2);
        assertThat(again.registered() + again.updated()).isZero();

        // Without a route: the periodic pass handles the tables according to the FLAGS (tables()).
        IcebergCatalogs jdbc = new IcebergCatalogs(new IcebergSettings(db.jdbcUrl, db.user, db.password, "graal", "s3://graal-iceberg/",
                "", "", "us-east-1", "", "", ""));
        this.polaris.namespaces.remove("t_fantome");
        this.polaris.tables.remove("t_fantome.x");
        this.polaris.tables.remove("t_energie_demo.elsewhere");
        this.polaris.tables.put("t_energie_demo.leak", leak.get(0));
        String reel2 = reel.append("reel", p + "reel/data/2.parquet");
        this.polaris.tables.put("t_energie_demo.reel", reel2);
        // No flag: nothing.
        PolarisCatalog.Report idle = flagged(jdbc, PolarisSettings.Mode.JDBC, false, false, false).tables().block();
        assertThat(idle.registered() + idle.updated() + idle.unchanged()).isZero();
        // Step 2 (shadow registration, facade open): the gap is NAMED, Polaris is not overwritten.
        assertThat(flagged(jdbc, PolarisSettings.Mode.JDBC, true, false, false).tables().block().failures())
                .singleElement().asString().contains("t_energie_demo.reel");
        assertThat(this.polaris.tables.get("t_energie_demo.reel")).isEqualTo(reel2);
        // Rollback: reverse takes precedence over shadow registration — JDBC receives reel2.
        assertThat(flagged(jdbc, PolarisSettings.Mode.JDBC, true, false, true).tables().block().updated()).isEqualTo(1);
        assertThat(rows(db).get("reel")[0]).isEqualTo(reel2);
        // Step 4.2 (facade frozen): JDBC is the truth, Polaris is OVERWRITTEN.
        this.polaris.tables.put("t_energie_demo.reel", ok.get(0));
        assertThat(flagged(jdbc, PolarisSettings.Mode.JDBC, true, true, false).tables().block().updated()).isEqualTo(1);
        assertThat(this.polaris.tables.get("t_energie_demo.reel")).isEqualTo(reel2);
        // Rest mode: Polaris is the master, the pass touches no table whatever the flags.
        PolarisCatalog.Report rest = flagged(jdbc, PolarisSettings.Mode.REST, true, true, false).tables().block();
        assertThat(rest.registered() + rest.updated() + rest.unchanged()).isZero();
        assertThat(rest.failures()).isEmpty();
    }

    private PolarisCatalog flagged(IcebergCatalogs jdbc, PolarisSettings.Mode mode, boolean shadow, boolean frozen, boolean reverse) {
        return catalog(jdbc, flags(mode, shadow, frozen, reverse)).withFileIO(new org.apache.iceberg.inmemory.InMemoryFileIO());
    }

    /** REAL Iceberg tables (metadata, manifests) in the in-memory FileIO, under s3://graal-iceberg/t_energie_demo/. */
    static final class Reel {
        private final org.apache.iceberg.inmemory.InMemoryCatalog catalog = new org.apache.iceberg.inmemory.InMemoryCatalog();
        private final Map<String, org.apache.iceberg.Table> tables = new HashMap<>();

        Reel() {
            this.catalog.initialize("reel", Map.of(org.apache.iceberg.CatalogProperties.WAREHOUSE_LOCATION, "s3://graal-iceberg"));
            this.catalog.createNamespace(org.apache.iceberg.catalog.Namespace.of("t_energie_demo"));
        }

        /** The table created (at {@code location} if non-null), then one append per file: one metadata.json per version. */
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
    @DisplayName("graal's catalog reads Polaris in rest mode: columns through Iceberg's SchemaParser, latest snapshot")
    void listingFromPolaris() {
        this.catalog.ensureTenantNamespace(this.energy).block();
        this.polaris.tables.put("t_energie_demo.temperature_quotidienne", "s3://graal-iceberg/t_energie_demo/t/metadata/1.json");
        IcebergTableListing listing = new IcebergTableListing(
                new IcebergCatalogs(new IcebergSettings("", "", "", "graal", "s3://graal-iceberg/", "", "", "us-east-1", "", "", "")), this.catalog);
        List<graal.systems.core.catalog.EngineTable> tables = listing.listTables(this.energy, 10).collectList().block();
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
        // the synchronization limit (MAX_TABLES + 1) also applies to Polaris
        this.polaris.tables.put("t_energie_demo.consommation", "s3://graal-iceberg/t_energie_demo/c/metadata/1.json");
        assertThat(listing.listTables(this.energy, 1).collectList().block()).hasSize(1);
        assertThat(listing.listTables(this.energy, 10).collectList().block()).hasSize(2);
    }

    @Test
    @DisplayName("rest mode: record, history and statistics read from the table that Polaris points to; no table or manifest outside the tenant prefix")
    void singleTableFromPolaris() throws Exception {
        this.catalog.ensureTenantNamespace(this.energy).block();
        this.catalog.withFileIO(new org.apache.iceberg.inmemory.InMemoryFileIO());
        IcebergTableListing listing = new IcebergTableListing(
                new IcebergCatalogs(new IcebergSettings("", "", "", "graal", "s3://graal-iceberg/", "", "", "us-east-1", "", "", "")), this.catalog);
        Reel reel = new Reel();
        String p = "s3://graal-iceberg/t_energie_demo/";
        List<String> ok = reel.create("reel", null, p + "reel/data/1.parquet", p + "reel/data/2.parquet");
        this.polaris.tables.put("t_energie_demo.reel", ok.get(2));

        graal.systems.core.catalog.EngineTable t = listing.loadTable(this.energy, "reel").block();
        assertThat(t.metadataLocation()).isEqualTo(ok.get(2));
        assertThat(t.columns()).singleElement().satisfies(c -> assertThat(c.name()).isEqualTo("x"));
        assertThat(listing.snapshots(this.energy, "reel", 10).collectList().block()).hasSize(2)
                .first().satisfies(s -> assertThat(s.current()).isTrue());
        assertThat(listing.statistics(this.energy, "reel").block().recordCount()).isEqualTo(2L);
        assertThat(listing.loadTable(this.energy, "absent").blockOptional()).isEmpty();

        // A commit that went through Polaris points to the manifest of ANOTHER tenant: its bounds are never read back.
        org.apache.iceberg.io.OutputFile out = new org.apache.iceberg.inmemory.InMemoryFileIO()
                .newOutputFile("s3://graal-iceberg/t_other/vol/metadata/" + java.util.UUID.randomUUID() + "-m0.avro");
        org.apache.iceberg.ManifestWriter<org.apache.iceberg.DataFile> writer =
                org.apache.iceberg.ManifestFiles.write(2, org.apache.iceberg.PartitionSpec.unpartitioned(), out, null);
        writer.add(org.apache.iceberg.DataFiles.builder(org.apache.iceberg.PartitionSpec.unpartitioned())
                .withPath("s3://graal-iceberg/t_other/vol/data/1.parquet").withFileSizeInBytes(10).withRecordCount(1)
                .withFormat(org.apache.iceberg.FileFormat.PARQUET).build());
        writer.close();
        reel.create("vol", null);
        org.apache.iceberg.Table vol = reel.tables.get("vol");
        vol.newAppend().appendManifest(writer.toManifestFile()).commit();
        this.polaris.tables.put("t_energie_demo.vol", Reel.meta(vol));
        assertThat(listing.loadTable(this.energy, "vol").block()).isNotNull();
        assertThatThrownBy(() -> listing.statistics(this.energy, "vol").block())
                .isInstanceOf(org.apache.iceberg.exceptions.ForbiddenException.class).hasMessageContaining("t_other/vol/metadata/");

        // A table placed at another tenant: refused as soon as its metadata is read.
        List<String> elsewhere = reel.create("elsewhere", "s3://graal-iceberg/t_other/elsewhere");
        this.polaris.tables.put("t_energie_demo.elsewhere", elsewhere.get(0));
        assertThatThrownBy(() -> listing.loadTable(this.energy, "elsewhere").block())
                .isInstanceOf(org.apache.iceberg.exceptions.ForbiddenException.class).hasMessageContaining("t_other/elsewhere");

        // A manifest LIST at another tenant: the commit wrote it there (write.metadata.path), then the
        // property was removed — the metadata came back under the prefix, not the current snapshot.
        reel.create("list", null, p + "list/data/1.parquet");
        org.apache.iceberg.Table items = reel.tables.get("list");
        items.updateProperties().set("write.metadata.path", "s3://graal-iceberg/t_other/list/metadata").commit();
        items.newRowDelta().addDeletes(org.apache.iceberg.FileMetadata.deleteFileBuilder(org.apache.iceberg.PartitionSpec.unpartitioned())
                .ofPositionDeletes().withPath(p + "list/data/1-deletes.parquet").withFileSizeInBytes(10).withRecordCount(1)
                .withFormat(org.apache.iceberg.FileFormat.PARQUET).build()).commit();
        items.updateProperties().remove("write.metadata.path").commit();
        String foreignList = items.currentSnapshot().manifestListLocation();
        assertThat(foreignList).startsWith("s3://graal-iceberg/t_other/");
        assertThat(Reel.meta(items)).startsWith(p);
        this.polaris.tables.put("t_energie_demo.list", Reel.meta(items));
        assertThat(listing.loadTable(this.energy, "list").block()).isNotNull();
        assertThatThrownBy(() -> listing.statistics(this.energy, "list").block())
                .isInstanceOf(org.apache.iceberg.exceptions.ForbiddenException.class).hasMessageContaining(foreignList);

        // A DELETE manifest at another tenant, carried by a list under the prefix (next append).
        items.newAppend().appendFile(org.apache.iceberg.DataFiles.builder(org.apache.iceberg.PartitionSpec.unpartitioned())
                .withPath(p + "list/data/2.parquet").withFileSizeInBytes(10).withRecordCount(1)
                .withFormat(org.apache.iceberg.FileFormat.PARQUET).build()).commit();
        assertThat(items.currentSnapshot().manifestListLocation()).startsWith(p);
        List<org.apache.iceberg.ManifestFile> deletes = items.currentSnapshot().deleteManifests(items.io());
        assertThat(deletes).singleElement().satisfies(m -> assertThat(m.path()).startsWith("s3://graal-iceberg/t_other/"));
        this.polaris.tables.put("t_energie_demo.list", Reel.meta(items));
        assertThatThrownBy(() -> listing.statistics(this.energy, "list").block())
                .isInstanceOf(org.apache.iceberg.exceptions.ForbiddenException.class).hasMessageContaining(deletes.get(0).path());

        // s3a://: the same address as s3://, under the prefix as elsewhere.
        reel.create("en_s3a", "s3a://graal-iceberg/t_energie_demo/en_s3a", "s3a://graal-iceberg/t_energie_demo/en_s3a/data/1.parquet");
        this.polaris.tables.put("t_energie_demo.en_s3a", Reel.meta(reel.tables.get("en_s3a")));
        assertThat(listing.statistics(this.energy, "en_s3a").block().recordCount()).isEqualTo(1L);
        List<String> s3aElsewhere = reel.create("s3a_elsewhere", "s3a://graal-iceberg/t_other/s3a_elsewhere");
        this.polaris.tables.put("t_energie_demo.s3a_elsewhere", s3aElsewhere.get(0));
        assertThatThrownBy(() -> listing.loadTable(this.energy, "s3a_elsewhere").block())
                .isInstanceOf(org.apache.iceberg.exceptions.ForbiddenException.class).hasMessageContaining("t_other/s3a_elsewhere");

        // Prefix of ANOTHER tenant whose name extends this one's: t_energie is not t_energie_demo.
        Tenant court = tenant("energie");
        this.catalog.ensureTenantNamespace(court).block();
        this.polaris.tables.put("t_energie.reel", ok.get(2));
        assertThatThrownBy(() -> listing.loadTable(court, "reel").block())
                .isInstanceOf(org.apache.iceberg.exceptions.ForbiddenException.class).hasMessageContaining("outside of s3://graal-iceberg/t_energie/");
    }

    @Test
    @DisplayName("rest mode, reads governed: the statistics never read the manifest of another table of the tenant")
    void governedStatisticsKeepToTheirTable() throws Exception {
        this.catalog.ensureTenantNamespace(this.energy).block();
        org.apache.iceberg.inmemory.InMemoryFileIO files = new org.apache.iceberg.inmemory.InMemoryFileIO();
        this.catalog.withFileIO(files);
        IcebergCatalogs none = new IcebergCatalogs(new IcebergSettings("", "", "", "graal", "s3://graal-iceberg/", "", "", "us-east-1", "", "", ""));
        java.util.concurrent.atomic.AtomicBoolean governed = new java.util.concurrent.atomic.AtomicBoolean();
        IcebergTableListing listing = new IcebergTableListing(none, this.catalog, governed::get);
        Reel reel = new Reel();
        String p = "s3://graal-iceberg/t_energie_demo/";
        reel.create("notes", null, p + "notes/data/1.parquet");
        org.apache.iceberg.Table notes = reel.tables.get("notes");
        // One that keeps its metadata elsewhere under the tenant's prefix: these are its own files too.
        reel.create("apart", null);
        org.apache.iceberg.Table apart = reel.tables.get("apart");
        apart.updateProperties().set("write.metadata.path", p + "apart_metadata").commit();
        reel.append("apart", p + "apart/data/1.parquet");
        assertThat(apart.currentSnapshot().manifestListLocation()).startsWith(p + "apart_metadata/");
        this.polaris.tables.put("t_energie_demo.notes", Reel.meta(notes));
        this.polaris.tables.put("t_energie_demo.apart", Reel.meta(apart));
        governed.set(true);
        assertThat(listing.statistics(this.energy, "notes").block().recordCount()).isEqualTo(1L);
        assertThat(listing.statistics(this.energy, "apart").block().recordCount()).isEqualTo(1L);

        // A commit takes in a manifest that lies with another table.
        org.apache.iceberg.ManifestWriter<org.apache.iceberg.DataFile> writer = org.apache.iceberg.ManifestFiles.write(2,
                org.apache.iceberg.PartitionSpec.unpartitioned(),
                files.newOutputFile(p + "salaries/metadata/" + java.util.UUID.randomUUID() + "-m0.avro"), null);
        writer.add(org.apache.iceberg.DataFiles.builder(org.apache.iceberg.PartitionSpec.unpartitioned())
                .withPath(p + "salaries/data/1.parquet").withFileSizeInBytes(10).withRecordCount(41)
                .withFormat(org.apache.iceberg.FileFormat.PARQUET).build());
        writer.close();
        notes.newAppend().appendManifest(writer.toManifestFile()).commit();
        this.polaris.tables.put("t_energie_demo.notes", Reel.meta(notes));
        governed.set(false);
        assertThat(listing.statistics(this.energy, "notes").block().recordCount()).isEqualTo(42L);
        // What was computed before a module governed the reads is not served after.
        governed.set(true);
        assertThatThrownBy(() -> listing.statistics(this.energy, "notes").block())
                .isInstanceOf(org.apache.iceberg.exceptions.ForbiddenException.class).hasMessageContaining(p + "salaries/metadata/");
    }

    @Test
    @DisplayName("rest mode: statistics refused beyond the facade bounds (list size, number of manifests), refusal kept in cache")
    void manifestBounds() {
        this.catalog.ensureTenantNamespace(this.energy).block();
        this.catalog.withFileIO(new org.apache.iceberg.inmemory.InMemoryFileIO());
        IcebergTableListing listing = new IcebergTableListing(
                new IcebergCatalogs(new IcebergSettings("", "", "", "graal", "s3://graal-iceberg/", "", "", "us-east-1", "", "", "")), this.catalog);
        Reel reel = new Reel();
        String p = "s3://graal-iceberg/t_energie_demo/";
        List<String> two = reel.create("two", null, p + "two/data/1.parquet", p + "two/data/2.parquet"); // two manifests
        this.polaris.tables.put("t_energie_demo.two", two.get(2));
        List<String> oneValue = reel.create("une", null, p + "une/data/1.parquet");
        this.polaris.tables.put("t_energie_demo.une", oneValue.get(1));

        this.catalog.maxManifests = 1;
        assertThatThrownBy(() -> listing.statistics(this.energy, "two").block())
                .isInstanceOf(org.apache.iceberg.exceptions.BadRequestException.class).hasMessageContaining("2 manifests, at most 1");
        this.catalog.maxManifests = IcebergRestHandler.MAX_MANIFESTS_PER_COMMIT;
        // the same snapshot remains refused without rereading its list: the refusal is cached
        assertThatThrownBy(() -> listing.statistics(this.energy, "two").block())
                .isInstanceOf(org.apache.iceberg.exceptions.BadRequestException.class).hasMessageContaining("2 manifests, at most 1");

        // the list's size is read BEFORE it
        this.catalog.maxManifestListBytes = 1;
        assertThatThrownBy(() -> listing.statistics(this.energy, "une").block())
                .isInstanceOf(org.apache.iceberg.exceptions.BadRequestException.class).hasMessageContaining("manifest list of");
        this.catalog.maxManifestListBytes = PolarisCatalog.MAX_MANIFEST_LIST_BYTES;

        // a new snapshot (new key) is checked again, within the default bounds
        reel.append("two", p + "two/data/3.parquet");
        this.polaris.tables.put("t_energie_demo.two", Reel.meta(reel.tables.get("two")));
        assertThat(listing.statistics(this.energy, "two").block().recordCount()).isEqualTo(3L);
    }

    @Test
    @DisplayName("an unreadable loadTable response from the REST catalog remains a table (without columns), never a vanished table")
    void unreadableRestTableIsKept() {
        tools.jackson.databind.node.ObjectNode response = tools.jackson.databind.node.JsonNodeFactory.instance.objectNode()
                .put("graal-table-name", "abimee");
        response.putObject("metadata").putArray("schemas").addObject().put("schema-id", 0).put("type", "not-a-struct");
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

    /** In-memory assignments, at the TENANT (like the Catalog Reader/Contributor/Owner roles). */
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
