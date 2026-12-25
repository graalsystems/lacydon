package graal.systems.system.iceberg;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.AuthenticationType;
import graal.systems.core.FeatureDisabledException;
import graal.systems.core.InternalAuthentication;
import graal.systems.core.Tenant;
import graal.systems.core.User;
import graal.systems.core.reactive.Blocking;
import graal.systems.security.rbac.AbstractRbacService;
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.RbacService;
import graal.systems.security.rbac.Scope;
import graal.systems.system.TenantSchemas;
import graal.systems.system.port.TenantManagerInputPort;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.oauth2.jwt.Jwt;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Apache Polaris, the platform's Iceberg REST catalog (ADR 0087), as graal-api administers it.
 *
 * <h2>What graal-api keeps in it</h2>
 * <ul>
 *   <li><strong>The single catalog</strong> ({@code INTERNAL} type), base {@code s3://<bucket>/[<prefix>/]}:
 *       the namespaces land there on {@code t_<tenant>/}, the prefix of the JDBC catalog (resumed without
 *       copying). S3 profile with the RGW's STS, {@code kmsUnavailable} (the RGW has no KMS: without it,
 *       Polaris asks for {@code kms:DescribeKey}, which STS rejects — measured). Polaris bounds the location
 *       of every table to that of its namespace, BY DEFAULT: that is what closes the red criterion of
 *       ADR 0084 (measured, ADR 0087). No {@code polaris.config.*} override survives there, except purge
 *       on DROP, SWITCHED OFF ({@code false}, ADR 0117: graal-api purges in place of Polaris): the
 *       reconciliation
 *       removes any other, ERROR log.</li>
 *   <li><strong>One namespace per tenant</strong>, {@code t_<tenant>}, property {@code graal.tenant},
 *       location COMPUTED by Polaris (never chosen: a custom namespace location is refused
 *       by Polaris, measured) and checked here.</li>
 *   <li><strong>The RBAC projection</strong>: per tenant, three catalog roles ({@link Right})
 *       on {@code t_<tenant>} and three principal roles that carry them; each principal
 *       {@code <tenant>~<id>} receives the roles of its graal permissions ({@code /catalog/read}, {@code /edit},
 *       {@code /delete}). Written ON USE (run token issuance), checked by the periodic reconciliation,
 *       which REMOVES a role whose principal no longer has the permission, or that nobody should have
 *       assigned. graal's RBAC remains the source; graal-api is the only administrator of Polaris.</li>
 *   <li><strong>The platform</strong>: {@code trino-catalog} (Trino's catalog), role
 *       {@value #TRINO_ROLE}, {@code CATALOG_MANAGE_CONTENT} on the catalog. Trino does not talk to
 *       Polaris as the session user: isolation of SQL queries remains graal-api's EXPLAIN check
 *       (ADR 0087 §5). The location bound applies to it too (measured).</li>
 *   <li><strong>Registration</strong> of the JDBC catalog tables ({@code register}, ADR 0084 §5
 *       steps 2 and 4) and the <strong>reverse reconciliation</strong> (rollback: Polaris → JDBC).</li>
 * </ul>
 */
@Slf4j
public class PolarisCatalog implements graal.systems.system.adapter.IcebergCatalogAccessAdapter {

    /** The technical client to which the issuer returns a token (client_credentials), and no other. */
    public static final String TRINO_CLIENT = "trino-catalog";
    /** Trino's role (catalog AND principal). */
    static final String TRINO_ROLE = "graal_trino";
    /** The catalog role that Polaris creates with every catalog (root's): graal does not touch it. */
    static final String CATALOG_ADMIN_ROLE = "catalog_admin";
    static final Duration GRANTS_TTL = Duration.ofSeconds(60);
    static final String TENANT_PROPERTY = "graal.tenant";
    /**
     * The only catalog configuration override graal sets. Until 2026-11-12: {@code true} (Trino purges on
     * DROP TABLE, measured). Since ADR 0117 (#446): {@code false} — the Polaris 1.8.0 purge exhausts the single S3
     * pool
     * of the process and puts EVERY tenant in 500 (measured). Polaris therefore refuses any purge (403), whatever
     * the
     * client; graal-api drops the table without purge and erases the files itself ({@link IcebergTablePurges},
     * {@link IcebergPolarisRelay}), at a capped rate. The reconciliation sets {@code false} back if someone
     * changes it.
     */
    static final String DROP_WITH_PURGE = "polaris.config.drop-with-purge.enabled";
    static final String DROP_WITH_PURGE_VALUE = "false";
    static final String BASE_LOCATION = "default-base-location";
    /**
     * The ONLY properties the catalog keeps (security review of the Polaris lot, item 5): an
     * ALLOWLIST, because Polaris 1.8.0 also reads historical aliases without prefix
     * ({@code allow.overlapping.table.location}, {@code FeatureConfiguration#legacyCatalogConfig}) which
     * would reopen the red criterion without carrying {@code polaris.config.}.
     */
    static final Set<String> CATALOG_PROPERTIES = Set.of(BASE_LOCATION, DROP_WITH_PURGE);

    /**
     * A graal permission on a tenant's catalog, and the Polaris privileges of its role, set on
     * {@code t_<tenant>} (inherited by its tables and sub-namespaces). No
     * {@code NAMESPACE_WRITE_PROPERTIES} (the {@code graal.tenant} property belongs to nobody), no
     * {@code NAMESPACE_DROP} (the tenant's namespace belongs to graal), no management permission.
     *
     * <p><strong>No VIEW write</strong> (security review of the Polaris lot, item 1): as long as
     * SQL isolation between tenants is graal-api's EXPLAIN check (ADR 0087 §5), a view
     * redefined by a run BETWEEN the EXPLAIN and the execution would make {@code graal-query} read another
     * tenant's table — Trino reads under a platform principal. Views will return with the OPA decision
     * point served by graal-api (step 5). Trino does not read REST views either
     * ({@code iceberg.rest-catalog.view-endpoints-enabled=false}, chart).</p>
     */
    enum Right {
        READ("read", List.of("NAMESPACE_LIST", "NAMESPACE_READ_PROPERTIES", "TABLE_READ_DATA")),
        EDIT("edit", List.of("NAMESPACE_CREATE", "TABLE_CREATE", "TABLE_WRITE_DATA")),
        DELETE("delete", List.of("TABLE_DROP"));

        final String suffix;
        final List<String> privileges;

        Right(String suffix, List<String> privileges) {
            this.suffix = suffix;
            this.privileges = privileges;
        }

        /** The name of the role (catalog AND principal) for this permission on namespace {@code ns}. */
        String role(String ns) {
            return ns + "__" + this.suffix;
        }
    }

    private final PolarisSettings settings;
    private final IcebergOidcIssuer issuer;
    private final PolarisClient client;
    private final RbacService rbac;
    private final TenantManagerInputPort tenants;
    private final IcebergCatalogs jdbc;

    private volatile boolean prepared;
    /** The tenants whose namespace and roles are ready, in this process. */
    private final Set<String> namespacesReady = ConcurrentHashMap.newKeySet();
    /**
     * By {@code <tenant>/<principal>}: the permissions LAST projected and their expiry. A use skips the
     * projection only if the wanted permissions are those (security review of the Polaris lot, item 2).
     */
    private final Map<String, Projected> grantsFresh = new ConcurrentHashMap<>();

    record Projected(Set<Right> rights, Instant until) {
    }

    /**
     * @param issuer {@code null} without a signing key: Polaris would trust no token, nothing is projected
     * @param client {@code null} without a Polaris URL
     */
    public PolarisCatalog(PolarisSettings settings, IcebergOidcIssuer issuer, PolarisClient client,
                          RbacService rbac, TenantManagerInputPort tenants, IcebergCatalogs jdbc) {
        this.settings = settings;
        this.issuer = issuer;
        this.client = client;
        this.rbac = rbac;
        this.tenants = tenants;
        this.jdbc = jdbc;
    }

    public PolarisSettings settings() {
        return this.settings;
    }

    /** The administration client ({@code root}); {@code null} if Polaris is not armed. */
    PolarisClient client() {
        requireEnabled();
        return this.client;
    }

    /** The issuer, {@code null} without a key. */
    public IcebergOidcIssuer issuer() {
        return this.issuer;
    }

    /** Polaris reachable AND a key to talk to it. */
    @Override
    public boolean enabled() {
        return this.client != null && this.issuer != null;
    }

    /** The switchover flag: runs and Trino are on Polaris. */
    @Override
    public boolean rest() {
        return this.settings.rest();
    }

    private void requireEnabled() {
        if (!enabled()) {
            throw new FeatureDisabledException("iceberg.polaris");
        }
    }

    // ── Bootstrap ─────────────────────────────────────────────────────────────────────────────────

    /** The catalog base: {@code s3://<bucket>/[<prefix>/]}. */
    String base() {
        PolarisSettings.Storage st = this.settings.storage();
        String p = StringUtils.strip(StringUtils.defaultString(st.keyPrefix()), "/");
        return "s3://" + st.bucket() + "/" + (p.isEmpty() ? "" : p + "/");
    }

    /** Catalog, platform permissions. BLOCKING, idempotent, memoized after success. */
    void prepare() {
        requireEnabled();
        if (this.prepared) {
            return;
        }
        synchronized (this) {
            if (this.prepared) {
                return;
            }
            JsonNode catalog = this.client.loadCatalog().orElse(null);
            if (catalog == null) {
                PolarisSettings.Storage s = this.settings.storage();
                if (StringUtils.isAnyBlank(s.bucket(), s.stsRoleArn())) {
                    throw new IllegalStateException("Polaris: catalog '" + this.settings.catalog()
                            + "' does not exist and the storage profile is incomplete (bucket, STS role) — ADR 0087");
                }
                this.client.createCatalog(catalogRequest());
                log.info("Polaris: catalog '{}' created (base {}), {}", this.settings.catalog(), base(), s);
            } else {
                checkCatalog(catalog);
            }
            ensurePlatform();
            this.prepared = true;
        }
    }

    /** The catalog creation request (ADR 0087): no key — Polaris takes those of ITS environment. */
    ObjectNode catalogRequest() {
        PolarisSettings.Storage s = this.settings.storage();
        ObjectNode c = PolarisClient.JSON.createObjectNode();
        c.put("name", this.settings.catalog());
        c.put("type", "INTERNAL");
        ObjectNode props = c.putObject("properties");
        props.put("default-base-location", base());
        props.put(DROP_WITH_PURGE, DROP_WITH_PURGE_VALUE);
        ObjectNode st = c.putObject("storageConfigInfo");
        st.put("storageType", "S3");
        st.putArray("allowedLocations").add(base());
        st.put("roleArn", s.stsRoleArn());
        st.put("region", StringUtils.defaultIfBlank(s.region(), "us-east-1"));
        if (StringUtils.isNotBlank(s.endpoint())) {
            st.put("endpoint", s.endpoint());
        }
        if (StringUtils.isNotBlank(s.internalEndpoint())) {
            st.put("endpointInternal", s.internalEndpoint());
        }
        String sts = StringUtils.defaultIfBlank(s.stsEndpoint(), s.internalEndpoint());
        if (StringUtils.isNotBlank(sts)) {
            st.put("stsEndpoint", sts);
        }
        st.put("pathStyleAccess", true);
        st.put("kmsUnavailable", true);
        return c;
    }

    /**
     * The catalog existed. Its properties take EXACTLY {@link #CATALOG_PROPERTIES} again: any other one
     * (a {@code polaris.config.*} override or its historical alias, which would reopen the red criterion) is
     * REMOVED, ERROR log. A deviation of the BASE or of the {@code allowedLocations} makes the bootstrap be REFUSED
     * (security review of the Polaris lot, item 6): graal-api then issues no more tokens, rather than
     * letting namespaces be born outside the expected prefix. A false {@code kmsUnavailable} is logged
     * (an issuance failure, not a leak).
     */
    void checkCatalog(JsonNode catalog) {
        JsonNode props = catalog.path("properties");
        List<String> removed = new ArrayList<>();
        props.properties().forEach(e -> {
            if (!CATALOG_PROPERTIES.contains(e.getKey())) {
                removed.add(e.getKey() + "=" + e.getValue().asString(""));
            }
        });
        List<String> drift = new ArrayList<>();
        if (!base().equals(props.path(BASE_LOCATION).asString(""))) {
            drift.add(BASE_LOCATION + " " + props.path(BASE_LOCATION).asString("") + " ≠ " + base());
        }
        JsonNode st = catalog.path("storageConfigInfo");
        List<String> allowed = new ArrayList<>();
        st.path("allowedLocations").forEach(l -> allowed.add(l.asString("")));
        if (!allowed.equals(List.of(base()))) {
            drift.add("allowedLocations " + allowed + " ≠ [" + base() + "]");
        }
        if (!drift.isEmpty()) {
            throw new IllegalStateException("Polaris: catalog '" + this.settings.catalog() + "' differs from the configuration: "
                    + drift + " — no token is issued until it is fixed (ADR 0087, handoff catalogue-polaris)");
        }
        if (!removed.isEmpty() || !DROP_WITH_PURGE_VALUE.equals(props.path(DROP_WITH_PURGE).asString(""))) {
            this.client.updateCatalogProperties(catalog.path("entityVersion").asInt(), Map.of(BASE_LOCATION, base(), DROP_WITH_PURGE,
                    DROP_WITH_PURGE_VALUE));
            if (!removed.isEmpty()) {
                log.error("Polaris: properties removed from catalog '{}' (set outside graal): {} — ADR 0087",
                        this.settings.catalog(), removed);
            }
        }
        if (!st.path("kmsUnavailable").asBoolean(false)) {
            log.error("Polaris: catalog '{}' has kmsUnavailable false: the RGW STS will refuse policies with kms:DescribeKey (ADR 0087)",
                    this.settings.catalog());
        }
    }

    /** Trino's principal, its principal role, its catalog role and its single permission. BLOCKING. */
    void ensurePlatform() {
        ensureRole(TRINO_ROLE, Set.of(PolarisClient.Grant.onCatalog("CATALOG_MANAGE_CONTENT")));
        this.client.createPrincipal(TRINO_CLIENT);
        exactRoles(TRINO_CLIENT, Set.of(TRINO_ROLE));
    }

    /**
     * A catalog role with EXACTLY the permissions {@code grants} and the principal role of the same
     * name that carries it, and it alone. An extra permission is removed IN CASCADE (including a permission set on
     * a table or a view).
     */
    void ensureRole(String role, Set<PolarisClient.Grant> grants) {
        this.client.createCatalogRole(role);
        List<PolarisClient.Grant> current = this.client.grants(role);
        for (PolarisClient.Grant g : grants) {
            if (!current.contains(g)) {
                this.client.addGrant(role, g);
            }
        }
        List<PolarisClient.Grant> extra = current.stream().filter(g -> !grants.contains(g)).toList();
        for (PolarisClient.Grant g : extra) {
            this.client.revokeGrant(role, g, true);
        }
        if (!extra.isEmpty()) {
            log.error("Polaris: permissions removed from role {} (set outside graal): {}", role, extra);
        }
        this.client.createPrincipalRole(role);
        List<String> carried = this.client.catalogRolesOf(role);
        if (!carried.contains(role)) {
            this.client.assignCatalogRole(role, role);
        }
        for (String other : carried) {
            if (!other.equals(role)) {
                this.client.revokeCatalogRole(role, other);
                log.error("Polaris: catalog role {} removed from principal role {} (set outside graal)", other, role);
            }
        }
    }

    /**
     * A principal's principal roles become EXACTLY {@code roles}. Returns the number of removals.
     * Re-read AFTER writing, once (security review of the Polaris lot, item 4): two replicas projecting
     * the same principal at the same time do not leave a role that the last one did not want.
     */
    int exactRoles(String principal, Set<String> roles) {
        int removed = 0;
        List<String> before = null;
        for (int pass = 0; pass < 2; pass++) {
            List<String> current = this.client.principalRolesOf(principal);
            if (before == null) {
                before = current;
            }
            if (new java.util.HashSet<>(current).equals(roles)) {
                break;
            }
            for (String r : roles) {
                if (!current.contains(r)) {
                    this.client.assignPrincipalRole(principal, r);
                }
            }
            for (String r : current) {
                if (!roles.contains(r)) {
                    this.client.revokePrincipalRole(principal, r);
                    removed++;
                }
            }
        }
        if (!new java.util.HashSet<>(before).equals(roles)) {
            log.info("Polaris: roles of {} — {} (were {})", principal, roles, before);
        }
        return removed;
    }

    // ── Namespaces ─────────────────────────────────────────────────────────────────────────────

    /** {@code s3://<bucket>/[<prefix>/]t_<tenant>/} — the prefix of the JDBC catalog (resumed without copying). */
    String tenantLocation(String tenantId) {
        return locationOfNamespace(TenantSchemas.of(tenantId));
    }

    /** The tenant's namespace and its three roles, created if missing. Returns the namespace name. */
    @Override
    public Mono<String> ensureTenantNamespace(Tenant tenant) {
        if (!enabled()) {
            return Mono.error(new FeatureDisabledException("iceberg.polaris"));
        }
        if (this.namespacesReady.contains(tenant.getId())) {
            return Mono.just(TenantSchemas.of(tenant));
        }
        return Blocking.call(() -> namespaceBlocking(tenant.getId()));
    }

    String namespaceBlocking(String tenantId) {
        String ns = TenantSchemas.of(tenantId);
        if (this.namespacesReady.contains(tenantId)) {
            return ns;
        }
        prepare();
        JsonNode loaded = this.client.loadNamespace(ns).orElse(null);
        if (loaded == null) {
            try {
                this.client.createNamespace(ns, Map.of(TENANT_PROPERTY, tenantId));
                log.info("Polaris: namespace {} created for tenant {}", ns, tenantId);
            } catch (PolarisClient.PolarisException e) {
                if (e.status() != 409) {
                    throw e;
                }
            }
            loaded = this.client.loadNamespace(ns).orElseThrow(() ->
                    new IllegalStateException("Polaris: namespace " + ns + " not found right after its creation"));
        } else if (!tenantId.equals(loaded.path("properties").path(TENANT_PROPERTY).asString(""))) {
            // Namespace coming from shadow registration or from Trino (only the name is known): it gets attached.
            this.client.updateNamespaceProperties(ns, Map.of(TENANT_PROPERTY, tenantId));
        }
        String location = loaded.path("properties").path("location").asString("");
        if (!tenantLocation(tenantId).equals(StringUtils.appendIfMissing(location, "/"))) {
            log.error("Polaris: namespace {} is at {} and not at {} — its tables would not be taken over from the JDBC catalog (ADR 0087)",
                    ns, location, tenantLocation(tenantId));
        }
        ensureTenantRoles(ns);
        this.namespacesReady.add(tenantId);
        return ns;
    }

    /** The three roles of a tenant's namespace, exact permissions. BLOCKING. */
    void ensureTenantRoles(String ns) {
        for (Right right : Right.values()) {
            Set<PolarisClient.Grant> grants = new LinkedHashSet<>();
            right.privileges.forEach(p -> grants.add(PolarisClient.Grant.onNamespace(ns, p)));
            ensureRole(right.role(ns), grants);
        }
    }

    // ── RBAC projection ────────────────────────────────────────────────────────────────────────

    /** The permissions a principal holds from graal's RBAC on the tenant (current Reactor context). */
    Mono<Set<Right>> desiredRights(Tenant tenant) {
        Mono<Boolean> read = this.rbac.hasPermission(tenant, scope(tenant, CommonActions.CATALOG_READ));
        Mono<Boolean> edit = this.rbac.hasPermission(tenant, scope(tenant, CommonActions.CATALOG_EDIT));
        Mono<Boolean> delete = this.rbac.hasPermission(tenant, scope(tenant, CommonActions.CATALOG_DELETE));
        return Mono.zip(read.defaultIfEmpty(false), edit.defaultIfEmpty(false), delete.defaultIfEmpty(false))
                .map(t -> rights(t.getT1(), t.getT2(), t.getT3()));
    }

    static Set<Right> rights(boolean read, boolean edit, boolean delete) {
        Set<Right> r = EnumSet.noneOf(Right.class);
        if (read) {
            r.add(Right.READ);
        }
        if (edit) {
            r.add(Right.EDIT);
        }
        if (delete) {
            r.add(Right.DELETE);
        }
        return r;
    }

    private static Scope scope(Tenant tenant, String permission) {
        Scope s = new Scope();
        s.setType(CommonActions.TENANT);
        s.setId(tenant.getId());
        s.setPermission(permission);
        return s;
    }

    /**
     * The CURRENT principal (Reactor context): its permissions projected on the tenant's namespace, then
     * its Polaris principal name, which is also the {@code sub} of its token: {@code <tenant>~<identifier>}.
     */
    public Mono<String> projectCurrentPrincipal(Tenant tenant) {
        return ReactiveSecurityContextHolder.getContext()
                .map(SecurityContext::getAuthentication)
                .filter(InternalAuthentication.class::isInstance)
                .cast(InternalAuthentication.class)
                .switchIfEmpty(Mono.error(() -> new org.springframework.security.access.AccessDeniedException("no authenticated principal")))
                .flatMap(auth -> {
                    String principalId = AbstractRbacService.principalIdOf(auth);
                    if (StringUtils.isBlank(principalId) || principalId.contains(IcebergOidcIssuer.SEP)) {
                        return Mono.error(new org.springframework.security.access.AccessDeniedException("no identifiable principal"));
                    }
                    return desiredRights(tenant).flatMap(desired -> project(tenant, principalId, desired))
                            .thenReturn(IcebergOidcIssuer.subjectOf(tenant.getId(), principalId));
                });
    }

    /** Writes the gap between the wanted roles and the principal's. {@link #GRANTS_TTL} cache. */
    Mono<Void> project(Tenant tenant, String principalId, Set<Right> desired) {
        if (!enabled()) {
            return Mono.error(new FeatureDisabledException("iceberg.polaris"));
        }
        String key = tenant.getId() + "/" + principalId;
        Projected fresh = this.grantsFresh.get(key);
        if (fresh != null && fresh.rights().equals(desired) && Instant.now().isBefore(fresh.until())) {
            return Mono.empty();
        }
        String principal = IcebergOidcIssuer.subjectOf(tenant.getId(), principalId);
        return Blocking.call(() -> {
            String ns = namespaceBlocking(tenant.getId());
            this.client.createPrincipal(principal);
            Set<String> roles = new TreeSet<>();
            desired.forEach(r -> roles.add(r.role(ns)));
            exactRoles(principal, roles);
            this.grantsFresh.put(key, new Projected(Set.copyOf(desired), Instant.now().plus(GRANTS_TTL)));
            return Boolean.TRUE;
        }).then();
    }

    /** Prefix of the identifier of a dedicated Trino's principal: {@code engine-<warehouse>} (ADR 0104, lot 2). */
    public static final String ENGINE_PREFIX = "engine-";

    /**
     * The ONLY privileges of a dedicated engine (ADR 0113, follow-up 1), set on {@code t_<tenant>} and nothing
     * else, by
     * a role of the engine's OWN ({@link #engineRole}) that no graal token carries: read (like {@code __read}),
     * create and write tables (the {@code CREATE TABLE AS} of a SQL job {@code output=table}), and {@code
     * TABLE_DROP}
     * ({@code mode=replace}). Neither {@code NAMESPACE_CREATE} (the engine writes in the tenant's schema, creates
     * none),
     * nor ownership permission, nor {@code CATALOG_MANAGE_CONTENT}. graal-api checks the LAUNCHER's
     * {@code /catalog/edit} and {@code /catalog/delete} before writing under the engine's account.
     */
    static final List<String> ENGINE_PRIVILEGES = List.of("NAMESPACE_LIST", "NAMESPACE_READ_PROPERTIES", "TABLE_READ_DATA",
            "TABLE_CREATE", "TABLE_WRITE_DATA", "TABLE_DROP");

    /** Between the namespace and the warehouse in an engine's role name: {@code t_<tenant>__engine-<warehouse>}. */
    static final String ENGINE_ROLE_INFIX = "__" + ENGINE_PREFIX;

    public static String enginePrincipalId(String dwhId) {
        return ENGINE_PREFIX + dwhId;
    }

    /** The role (catalog AND principal) OWNED by the engine of warehouse {@code dwhId}, on namespace {@code ns}. */
    static String engineRole(String ns, String dwhId) {
        return ns + ENGINE_ROLE_INFIX + dwhId;
    }

    /** The EXACT permissions of an engine's role: {@link #ENGINE_PRIVILEGES} on {@code ns}, nothing at catalog level. */
    static Set<PolarisClient.Grant> engineGrants(String ns) {
        Set<PolarisClient.Grant> grants = new LinkedHashSet<>();
        ENGINE_PRIVILEGES.forEach(p -> grants.add(PolarisClient.Grant.onNamespace(ns, p)));
        return grants;
    }

    /** By {@code <tenant>/engine-<warehouse>}: the expiry of the engine's last projection (creation, token). */
    private final Map<String, Instant> enginesFresh = new ConcurrentHashMap<>();

    /**
     * Tells whether a dedicated Trino's warehouse still exists and what its secret generation is (ADR 0113): empty
     * if
     * the warehouse no longer exists. With no directory set, no warehouse exists (an engine token is then never
     * accepted).
     */
    @FunctionalInterface
    public interface EngineDirectory {
        Mono<Integer> generation(Tenant tenant, String dwhId);
    }

    private volatile EngineDirectory engines = (tenant, dwhId) -> Mono.empty();

    public void setEngineDirectory(EngineDirectory engines) {
        this.engines = engines == null ? (tenant, dwhId) -> Mono.empty() : engines;
    }

    public EngineDirectory engines() {
        return this.engines;
    }

    /** Tenant AND this engine's warehouse exist: otherwise an engine token already issued is worth nothing. */
    public Mono<Boolean> engineExists(String tenantId, String dwhId, Integer tokenGeneration) {
        // A token issued under ANOTHER secret generation (rotation) is worth nothing: without a claim, refused too.
        return this.tenants == null ? Mono.just(false)
                : this.tenants.findTenantById(tenantId)
                .flatMap(tenant -> this.engines.generation(tenant, dwhId))
                .map(current -> tokenGeneration != null && tokenGeneration.equals(current))
                .defaultIfEmpty(false);
    }

    /**
     * Creates (or repairs) the warehouse's OWN principal, its catalog role with EXACTLY {@link #engineGrants} and
     * its principal role of the same name; the principal carries ONLY that role (plus the {@code
     * t_<tenant>__read|edit}
     * shared with graal tokens, removed here if it held them from before ADR 0113, follow-up 1). Idempotent; a
     * recent projection ({@link #GRANTS_TTL}) is not redone (the token endpoint calls it on every issuance).
     */
    public Mono<Void> createEnginePrincipal(Tenant tenant, String dwhId) {
        if (!enabled()) {
            return Mono.error(new FeatureDisabledException("iceberg.polaris"));
        }
        String key = tenant.getId() + "/" + enginePrincipalId(dwhId);
        Instant fresh = this.enginesFresh.get(key);
        if (fresh != null && Instant.now().isBefore(fresh)) {
            return Mono.empty();
        }
        return Blocking.call(() -> {
            String ns = namespaceBlocking(tenant.getId());
            ensureEngineBlocking(tenant.getId(), ns, dwhId);
            this.enginesFresh.put(key, Instant.now().plus(GRANTS_TTL));
            return Boolean.TRUE;
        }).then();
    }

    /** Engine role (exact permissions), principal, this role as its ONLY one. Returns removal count. BLOCKING. */
    int ensureEngineBlocking(String tenantId, String ns, String dwhId) {
        String role = engineRole(ns, dwhId);
        String principal = IcebergOidcIssuer.subjectOf(tenantId, enginePrincipalId(dwhId));
        ensureRole(role, engineGrants(ns));
        this.client.createPrincipal(principal);
        int removed = exactRoles(principal, Set.of(role));
        // The engine's role is ITS alone: any other holder (assigned outside graal) loses it.
        for (String holder : this.client.principalsOf(role)) {
            if (!holder.equals(principal)) {
                this.client.revokePrincipalRole(holder, role);
                removed++;
                log.error("Polaris: engine role {} removed from {} (set outside graal)", role, holder);
            }
        }
        return removed;
    }

    /** Engine gone: its principal carries nothing, its role (catalog and principal) disappears. BLOCKING. */
    int dropEngineBlocking(String tenantId, String ns, String dwhId) {
        String principal = IcebergOidcIssuer.subjectOf(tenantId, enginePrincipalId(dwhId));
        int removed = 0;
        try {
            removed = exactRoles(principal, Set.of());
        } catch (PolarisClient.PolarisException e) {
            if (e.status() != 404) {
                throw e;
            }
        }
        String role = engineRole(ns, dwhId);
        this.client.deletePrincipalRole(role);
        this.client.deleteCatalogRole(role);
        this.enginesFresh.remove(tenantId + "/" + enginePrincipalId(dwhId));
        return removed;
    }

    /** Removes the roles, deletes the warehouse's principal and its own role; absent: no effect. */
    public Mono<Void> deleteEnginePrincipal(Tenant tenant, String dwhId) {
        if (!enabled()) {
            return Mono.empty();
        }
        return Blocking.call(() -> {
            dropEngineBlocking(tenant.getId(), TenantSchemas.of(tenant), dwhId);
            this.client.deletePrincipal(IcebergOidcIssuer.subjectOf(tenant.getId(), enginePrincipalId(dwhId)));
            this.grantsFresh.remove(tenant.getId() + "/" + enginePrincipalId(dwhId));
            return Boolean.TRUE;
        }).then();
    }

    /**
     * The engines of a namespace, at reconciliation: those named by a principal {@code <tenant>~engine-*} or a role
     * {@code t_<tenant>__engine-*}. Existing warehouse: role and principal repaired ({@link
     * #ensureEngineBlocking}) —
     * this is also the migration of an engine that carried the shared roles; vanished warehouse: roles removed,
     * engine
     * role deleted ({@link #dropEngineBlocking}). Returns the number of removals.
     */
    Mono<Integer> reconcileEngines(Tenant tenant, String ns) {
        String prefix = tenant.getId() + IcebergOidcIssuer.SEP + ENGINE_PREFIX;
        String rolePrefix = ns + ENGINE_ROLE_INFIX;
        return Blocking.call(() -> {
                    Set<String> ids = new TreeSet<>();
                    for (String p : this.client.principals()) {
                        if (p.startsWith(prefix) && p.length() > prefix.length()) {
                            ids.add(p.substring(prefix.length()));
                        }
                    }
                    for (String r : this.client.catalogRoles()) {
                        if (r.startsWith(rolePrefix) && r.length() > rolePrefix.length()) {
                            ids.add(r.substring(rolePrefix.length()));
                        }
                    }
                    return ids;
                })
                .flatMapMany(Flux::fromIterable)
                .concatMap(dwhId -> this.engines.generation(tenant, dwhId).hasElement()
                        .flatMap(exists -> Blocking.call(() -> {
                            if (exists) {
                                return ensureEngineBlocking(tenant.getId(), ns, dwhId);
                            }
                            int removed = dropEngineBlocking(tenant.getId(), ns, dwhId);
                            log.info("Polaris: engine {} of {} without a warehouse — roles removed, role {} deleted", dwhId, tenant.getId(),
                                    engineRole(ns, dwhId));
                            return removed;
                        })))
                .reduce(0, Integer::sum);
    }

    /** Tenant DELETED: the roles of its engines disappear with their assignments. Returns the number of roles deleted. */
    Mono<Integer> dropEngineRoles(String ns) {
        String rolePrefix = ns + ENGINE_ROLE_INFIX;
        return Blocking.call(() -> {
            int dropped = 0;
            for (String r : this.client.catalogRoles()) {
                if (r.startsWith(rolePrefix)) {
                    this.client.deletePrincipalRole(r);
                    this.client.deleteCatalogRole(r);
                    dropped++;
                }
            }
            return dropped;
        });
    }

    /**
     * The CURRENT caller no longer has read permission: its roles are REMOVED at once, without waiting for the
     * reconciliation (security review of the Polaris lot, item 3) — a token already issued then stops being valid at
     * its next request. Nothing is created for a principal that does not exist yet.
     */
    public Mono<Void> revokeCurrentPrincipal(Tenant tenant) {
        return ReactiveSecurityContextHolder.getContext()
                .map(SecurityContext::getAuthentication)
                .filter(InternalAuthentication.class::isInstance)
                .cast(InternalAuthentication.class)
                .map(AbstractRbacService::principalIdOf)
                .filter(id -> StringUtils.isNotBlank(id) && !id.contains(IcebergOidcIssuer.SEP))
                .flatMap(principalId -> Blocking.call(() -> {
                    String principal = IcebergOidcIssuer.subjectOf(tenant.getId(), principalId);
                    try {
                        exactRoles(principal, Set.of());
                    } catch (PolarisClient.PolarisException e) {
                        if (e.status() != 404) {
                            throw e;
                        }
                    }
                    this.grantsFresh.remove(tenant.getId() + "/" + principalId);
                    return Boolean.TRUE;
                }))
                .then();
    }

    // ── Removal of a deleted tenant ────────────────────────────────────────────────────────────

    /** What {@link #removeTenant} removed, and how many objects Polaris refused to remove (each named in the log). */
    record TenantRemoval(int principals, int tables, int views, int namespaces, int roles, int refused) {
        boolean empty() {
            return principals + tables + views + namespaces + roles + refused == 0;
        }
    }

    /** Whether Polaris holds anything of the tenant: its namespace, a principal or a role. BLOCKING. */
    boolean holdsTenant(String tenantId) {
        requireEnabled();
        String ns = TenantSchemas.of(tenantId);
        return this.client.loadNamespace(ns).isPresent() || !principalsOfTenant(tenantId).isEmpty()
                || !catalogRolesOfNamespace(ns).isEmpty()
                || this.client.principalRoles().stream().anyMatch(r -> roleOf(ns, r));
    }

    /**
     * Removes what a DELETED tenant has in Polaris: its principals first (a token already issued stops being accepted),
     * then the tables (WITHOUT purge: graal-api erases the files), views and namespaces, deepest first, and the roles.
     * An object that Polaris refuses is tried once, named in an ERROR, and the rest carries on; a Polaris that does not
     * answer stops the removal with its exception. BLOCKING.
     */
    TenantRemoval removeTenant(String tenantId) {
        requireEnabled();
        String ns = TenantSchemas.of(tenantId);
        Removal removal = new Removal(tenantId);
        try {
            for (String principal : principalsOfTenant(tenantId)) {
                removal.principals += removal.remove("principal " + principal, () -> this.client.deletePrincipal(principal));
            }
            if (this.client.loadNamespace(ns).isPresent()) {
                removeNamespace(ns, removal);
            }
            // Never a bare prefix: t_ab__ also starts the namespace of a tenant ab--cd (t_ab__cd).
            for (String role : this.client.principalRoles().stream().filter(r -> roleOf(ns, r)).toList()) {
                removal.roles += removal.remove("principal role " + role, () -> this.client.deletePrincipalRole(role));
            }
            for (String role : catalogRolesOfNamespace(ns)) {
                removal.roles += removal.remove("catalog role " + role, () -> this.client.deleteCatalogRole(role));
            }
        } finally {
            forgetTenant(tenantId);
        }
        return new TenantRemoval(removal.principals, removal.tables, removal.views, removal.namespaces, removal.roles, removal.refused);
    }

    private List<String> principalsOfTenant(String tenantId) {
        String prefix = tenantId + IcebergOidcIssuer.SEP;
        return this.client.principals().stream().filter(p -> p.startsWith(prefix)).toList();
    }

    /** The catalog can be missing altogether (never created): it then holds no role. */
    private List<String> catalogRolesOfNamespace(String ns) {
        try {
            return this.client.catalogRoles().stream().filter(r -> roleOf(ns, r)).toList();
        } catch (PolarisClient.PolarisException e) {
            if (e.status() == 404) {
                return List.of();
            }
            throw e;
        }
    }

    /** A role of the namespace {@code ns}, by its exact name (an engine's infix has a {@code -}, no namespace does). */
    private static boolean roleOf(String ns, String role) {
        for (Right r : Right.values()) {
            if (r.role(ns).equals(role)) {
                return true;
            }
        }
        return role.startsWith(ns + ENGINE_ROLE_INFIX);
    }

    private void removeNamespace(String namespace, Removal removal) {
        String name = namespace.replace(PolarisClient.NS_SEP, ".");
        try {
            for (String child : this.client.listChildNamespaces(namespace)) {
                removeNamespace(child, removal);
            }
            for (String table : this.client.listTables(namespace)) {
                removal.tables += removal.remove("table " + name + "." + table, () -> this.client.dropTable(namespace, table));
            }
            for (String view : this.client.listViews(namespace)) {
                removal.views += removal.remove("view " + name + "." + view, () -> this.client.dropView(namespace, view));
            }
        } catch (PolarisClient.PolarisException e) {
            removal.refused("content of namespace " + name, e);
        }
        removal.namespaces += removal.remove("namespace " + name, () -> this.client.dropNamespace(namespace));
    }

    /** What this process remembers of the tenant: one created again with the same id gets its namespace and grants. */
    private void forgetTenant(String tenantId) {
        this.namespacesReady.remove(tenantId);
        String prefix = tenantId + "/";
        this.grantsFresh.keySet().removeIf(k -> k.startsWith(prefix));
        this.enginesFresh.keySet().removeIf(k -> k.startsWith(prefix));
    }

    /** The counts of one removal in progress. */
    private static final class Removal {
        private final String tenantId;
        private int principals;
        private int tables;
        private int views;
        private int namespaces;
        private int roles;
        private int refused;

        Removal(String tenantId) {
            this.tenantId = tenantId;
        }

        int remove(String what, Runnable call) {
            try {
                call.run();
                return 1;
            } catch (PolarisClient.PolarisException e) {
                refused(what, e);
                return 0;
            }
        }

        /** 503: Polaris does not answer, every later call would wait for nothing. */
        private void refused(String what, PolarisClient.PolarisException e) {
            if (e.status() == 503) {
                throw e;
            }
            this.refused++;
            log.error("Tenant {}: lake {} not removed, it remains ({})", this.tenantId, what, e.getMessage());
        }
    }

    // ── Reconciliation ─────────────────────────────────────────────────────────────────────────

    /** Outcome of a reconciliation or registration pass. */
    public record Report(int namespaces, int grantsRemoved, int registered, int updated, int unchanged, List<String> failures) {
    }

    /**
     * The work on the TABLES of a pass, driven by flags (ADR 0084 §5, no route) — in
     * {@code jdbc} mode only, Polaris not being the master yet:
     * <ul>
     *   <li>{@code reverse} (rollback): Polaris → JDBC ({@link #reverse()}), alone — it takes precedence
     *       over registration, which would undo its work;</li>
     *   <li>{@code shadow-register}: JDBC → Polaris ({@link #register(boolean)}), OVERWRITING what
     *       Polaris has moved forward if the facade is frozen (step 4.2: JDBC is the truth at switchover),
     *       otherwise without overwriting (step 2).</li>
     * </ul>
     */
    Mono<Report> tables() {
        if (this.settings.rest()) {
            return Mono.just(new Report(0, 0, 0, 0, 0, List.of()));
        }
        if (this.settings.reverse()) {
            return reverse();
        }
        return this.settings.shadowRegister() ? register(this.settings.facadeFrozen()) : Mono.just(new Report(0, 0, 0, 0, 0, List.of()));
    }

    /**
     * The periodic pass (leader replica): the catalog and the platform permissions are checked again;
     * for each tenant namespace, its roles get back their exact permissions and the roles of its
     * principals are recomputed from the RBAC — a role whose principal no longer has the permission is REMOVED, a
     * principal of another tenant loses its own. Then, in {@code jdbc} mode with shadow registration,
     * the JDBC tables are (re)registered. Never throws: a failure is logged and counted.
     */
    public Mono<Report> reconcile() {
        if (!enabled()) {
            return Mono.just(new Report(0, 0, 0, 0, 0, List.of()));
        }
        return Blocking.call(() -> {
                    synchronized (this) {
                        this.prepared = false;
                    }
                    prepare();
                    List<String> namespaces = this.client.listNamespaces();
                    checkForeignRoles(namespaces);
                    return namespaces;
                })
                .flatMap(namespaces -> Blocking.call(this::checkPrincipals).map(n -> {
                    this.foreignRolesRemoved = n;
                    return namespaces;
                }))
                .flatMap(namespaces -> {
                    List<String> failures = java.util.Collections.synchronizedList(new ArrayList<>());
                    int[] removed = {0};
                    return Flux.fromIterable(namespaces)
                            .concatMap(ns -> reconcileNamespace(ns)
                                    .doOnNext(n -> removed[0] += n)
                                    .onErrorResume(e -> {
                                        failures.add(ns + ": " + e.getMessage());
                                        log.warn("Polaris: reconciliation of namespace {} failed: {}", ns, e.toString());
                                        return Mono.empty();
                                    }))
                            .then(tables())
                            .map(reg -> {
                                List<String> all = new ArrayList<>(failures);
                                all.addAll(reg.failures());
                                return new Report(namespaces.size(), removed[0] + this.foreignRolesRemoved, reg.registered(), reg.updated(),
                                        reg.unchanged(), all);
                            });
                });
    }

    /** The removals by {@link #checkPrincipals} in the current pass (one pass at a time: leader replica). */
    private volatile int foreignRolesRemoved;

    /**
     * Each TENANT principal ({@code <tenant>~<id>}) keeps only {@code t_<its tenant>__*} roles
     * (security review of the Polaris lot, item 8): another principal role (for example
     * {@code service_admin}) could only have been assigned by a Polaris administrator, and is REMOVED from it.
     * Returns the number of removals. BLOCKING.
     */
    int checkPrincipals() {
        int removed = 0;
        for (String principal : this.client.principals()) {
            int sep = principal.indexOf(IcebergOidcIssuer.SEP);
            if (sep <= 0) {
                continue;
            }
            String ns = TenantSchemas.of(principal.substring(0, sep));
            Set<String> allowed = new TreeSet<>();
            for (Right r : Right.values()) {
                allowed.add(r.role(ns));
            }
            // An engine's principal also carries ITS role, and no other engine role.
            String id = principal.substring(sep + 1);
            if (id.startsWith(ENGINE_PREFIX) && id.length() > ENGINE_PREFIX.length()) {
                allowed.add(engineRole(ns, id.substring(ENGINE_PREFIX.length())));
            }
            for (String role : this.client.principalRolesOf(principal)) {
                if (!allowed.contains(role)) {
                    this.client.revokePrincipalRole(principal, role);
                    removed++;
                    log.error("Polaris: role {} removed from the tenant principal {} (set outside graal)", role, principal);
                }
            }
        }
        return removed;
    }

    /**
     * A catalog role that graal did not create (neither Polaris's, nor Trino's, nor a permission of an existing
     * namespace) is NAMED in an ERROR, not deleted: only a Polaris administrator could have created it.
     */
    void checkForeignRoles(List<String> namespaces) {
        Set<String> expected = new TreeSet<>(Set.of(CATALOG_ADMIN_ROLE, TRINO_ROLE));
        namespaces.forEach(ns -> {
            for (Right r : Right.values()) {
                expected.add(r.role(ns));
            }
        });
        // An engine's role ({@code t_<tenant>__engine-<warehouse>}) belongs to graal; an orphan is removed by reconcileEngines.
        List<String> foreign = this.client.catalogRoles().stream().filter(r -> !expected.contains(r))
                .filter(r -> namespaces.stream().noneMatch(ns -> r.startsWith(ns + ENGINE_ROLE_INFIX) && r.length() > (ns + ENGINE_ROLE_INFIX).length()))
                .toList();
        if (!foreign.isEmpty()) {
            log.error("Polaris: catalog roles set outside graal on '{}': {} — to be examined (ADR 0087)", this.settings.catalog(), foreign);
        }
    }

    /**
     * A namespace's tenant is derived from its NAME ({@code t_<id>}, exact inverse of
     * {@link TenantSchemas#of}), never from the {@code graal.tenant} property alone, which a platform
     * principal can rewrite (security review of the Polaris lot, item 7); the property is restored if
     * it differs.
     */
    private Mono<Integer> reconcileNamespace(String ns) {
        return Blocking.call(() -> this.client.loadNamespace(ns).orElse(null))
                .flatMap(loaded -> {
                    String tenantId = tenantOfName(ns);
                    if (tenantId == null) {
                        return Mono.just(0);
                    }
                    String property = loaded.path("properties").path(TENANT_PROPERTY).asString("");
                    boolean repair = !tenantId.equals(property);
                    return this.tenants.findTenantById(tenantId)
                            .flatMap(tenant -> Blocking.call(() -> {
                                // The property is restored ONLY for a tenant that exists (k3d POC of
                                // 2026-10-23, D3): a namespace of an unknown tenant is not adopted.
                                if (repair) {
                                    log.error("Polaris: property {} of namespace {} is '{}' — reset to {}", TENANT_PROPERTY, ns, property, tenantId);
                                    this.client.updateNamespaceProperties(ns, Map.of(TENANT_PROPERTY, tenantId));
                                }
                                ensureTenantRoles(ns);
                                return Boolean.TRUE;
                            })
                                    // Engines BEFORE the shared roles: an engine that carried them (before ADR 0113,
                                    // follow-up 1) already has its own when revokeStale removes them.
                                    .then(reconcileEngines(tenant, ns))
                                    .flatMap(engineRemovals -> revokeStale(tenant.getId(), ns, tenant).map(n -> n + engineRemovals)))
                            // Tenant DELETED: no principal keeps a role on its namespace anymore.
                            .switchIfEmpty(Mono.defer(() -> dropEngineRoles(ns).then(revokeStale(tenantId, ns, null))));
                });
    }

    /**
     * For each principal role of the namespace: every principal carrying it must be a principal of
     * THIS tenant, which still holds the permission in graal; otherwise the role is REMOVED from it. {@code tenant}
     * {@code null}: the tenant no longer exists, everything goes.
     */
    Mono<Integer> revokeStale(String tenantId, String ns, Tenant tenant) {
        String prefix = tenantId + IcebergOidcIssuer.SEP;
        return Blocking.call(() -> {
                    Map<Right, List<String>> holders = new LinkedHashMap<>();
                    for (Right r : Right.values()) {
                        try {
                            holders.put(r, this.client.principalsOf(r.role(ns)));
                        } catch (PolarisClient.PolarisException e) {
                            if (e.status() != 404) {
                                throw e;
                            }
                            holders.put(r, List.of());
                        }
                    }
                    return holders;
                })
                .flatMap(holders -> {
                    Set<String> principals = new TreeSet<>();
                    holders.values().forEach(principals::addAll);
                    Mono<Map<String, Set<Right>>> desired = tenant == null ? Mono.just(Map.of())
                            : Flux.fromIterable(principals)
                                    .filter(p -> p.startsWith(prefix))
                                    // An engine carries NO shared role (ADR 0113, follow-up 1): its own, assigned by reconcileEngines.
                                    .concatMap(p -> p.startsWith(prefix + ENGINE_PREFIX)
                                            ? Mono.just(Map.<String, Set<Right>>entry(p, Set.of()))
                                            : desiredFor(tenant, p.substring(prefix.length())).map(d -> Map.<String, Set<Right>>entry(p, d)))
                                    .collectMap(Map.Entry::getKey, Map.Entry::getValue);
                    return desired.flatMap(d -> Blocking.call(() -> {
                        int removed = 0;
                        for (Map.Entry<Right, List<String>> e : holders.entrySet()) {
                            for (String p : e.getValue()) {
                                if (!d.getOrDefault(p, Set.of()).contains(e.getKey())) {
                                    this.client.revokePrincipalRole(p, e.getKey().role(ns));
                                    removed++;
                                    log.info("Polaris: role {} removed from {} ({})", e.getKey().role(ns), p,
                                            tenant == null ? "tenant gone" : p.startsWith(prefix) ? "permission lost in graal" : "principal of another tenant");
                                }
                            }
                        }
                        if (removed > 0) {
                            this.grantsFresh.keySet().removeIf(k -> k.startsWith(tenantId + "/"));
                        }
                        return removed;
                    }));
                });
    }

    /**
     * The permissions of a principal designated by its identifier alone: it is evaluated as a USER
     * (groups included) then as an IDENTITY (client token, {@code azp}) — an identifier is only one
     * if it is not the other (UUID). Neither of them is a platform administrator.
     */
    Mono<Set<Right>> desiredFor(Tenant tenant, String principalId) {
        InternalAuthentication asUser = new InternalAuthentication(tenant.getId(), AuthenticationType.USER,
                User.builder().id(principalId).build(), principalId, List.of(), false, null);
        Jwt jwt = Jwt.withTokenValue("graal-catalog-projection").header("alg", "none")
                .issuer("http://graal-api.internal/iceberg-catalog").subject(principalId).claim("azp", principalId)
                .issuedAt(Instant.now()).expiresAt(Instant.now().plusSeconds(60)).build();
        InternalAuthentication asClient = new InternalAuthentication(tenant.getId(), AuthenticationType.CLIENT, null, jwt, List.of(), false, null);
        return desiredRights(tenant).contextWrite(ReactiveSecurityContextHolder.withAuthentication(asUser))
                .zipWith(desiredRights(tenant).contextWrite(ReactiveSecurityContextHolder.withAuthentication(asClient)))
                .map(t -> {
                    Set<Right> all = EnumSet.noneOf(Right.class);
                    all.addAll(t.getT1());
                    all.addAll(t.getT2());
                    return all;
                });
    }

    // ── Reading for graal's catalog (rest mode) ────────────────────────────────────────────────

    /**
     * At most {@code max} tables of the tenant's namespace, as Polaris serves them ({@code loadTable}:
     * the metadata, never the data) — graal's catalog reads them this way in {@code rest} mode.
     * BLOCKING. An unreadable table is returned by its name only (named in the log): the
     * catalog synchronization keeps it, without columns, instead of marking it {@code dropped}; a
     * table that disappeared between the list and the read is skipped.
     */
    List<JsonNode> tenantTables(Tenant tenant, int max) {
        requireEnabled();
        prepare();
        String ns = TenantSchemas.of(tenant);
        if (this.client.loadNamespace(ns).isEmpty()) {
            return List.of();
        }
        List<JsonNode> out = new ArrayList<>();
        for (String table : this.client.listTables(ns)) {
            if (out.size() >= max) {
                break;
            }
            try {
                this.client.loadTable(ns, table).ifPresent(t -> out.add(((ObjectNode) t).put("graal-table-name", table)));
            } catch (RuntimeException e) {
                log.warn("Polaris: table {}.{} unreadable for graal's catalog: {}", ns, table, e.getMessage());
                out.add(tools.jackson.databind.node.JsonNodeFactory.instance.objectNode().put("graal-table-name", table));
            }
        }
        return out;
    }

    /**
     * The table {@code name} of the tenant's namespace, as Polaris points to it, READ-ONLY: its
     * metadata file re-read from storage — the record, history and statistics of graal's catalog
     * in {@code rest} mode (the list goes through {@link #tenantTables}). {@code null} if the table
     * does not exist. The metadata file, the table location and its location properties
     * are under that of the namespace, otherwise {@code ForbiddenException}: graal-api reads with the catalog
     * account, never outside the tenant's prefix (Polaris already bounds it; we do not rely on it alone).
     * BLOCKING.
     */
    org.apache.iceberg.Table tenantTable(Tenant tenant, String name) {
        requireEnabled();
        prepare();
        String ns = TenantSchemas.of(tenant);
        String location = this.client.metadataLocation(ns, name).orElse(null);
        if (location == null) {
            return null;
        }
        String prefix = locationOfNamespace(ns);
        IcebergRestHandler.checkUnder(prefix, location);
        org.apache.iceberg.io.FileIO io = warehouseFileIO();
        org.apache.iceberg.TableMetadata m = org.apache.iceberg.TableMetadataParser.read(io, location);
        IcebergRestHandler.checkUnder(prefix, m.location());
        m.properties().forEach((k, v) -> {
            if (IcebergRestHandler.LOCATION_PROPERTIES.contains(k) && v != null) {
                IcebergRestHandler.checkUnder(prefix, v);
            }
        });
        return new org.apache.iceberg.BaseTable(new org.apache.iceberg.StaticTableOperations(m, io), ns + "." + name);
    }

    /**
     * Beyond this, the manifest list is not read (security review of 6821dfd2): 16 MiB amply
     * cover {@link IcebergRestHandler#MAX_MANIFESTS_PER_COMMIT} entries.
     */
    static final long MAX_MANIFEST_LIST_BYTES = 16L * 1024 * 1024;
    /** The bounds of {@link #checkCurrentManifests}; lowered by tests only. */
    long maxManifestListBytes = MAX_MANIFEST_LIST_BYTES;
    int maxManifests = IcebergRestHandler.MAX_MANIFESTS_PER_COMMIT;

    /**
     * Before the statistics read the manifests of the CURRENT snapshot: the manifest
     * list and every manifest (data AND deletes) are under the location of the tenant's
     * namespace. In {@code rest} mode, the facade no longer checks commits file by file;
     * graal-api, which reads with the catalog account, therefore never re-reads another tenant's
     * manifest (its min/max bounds), whatever a commit pointed to. The data files are not
     * read. Bounds of the facade (security review of 6821dfd2): the list size is read BEFORE
     * the list itself ({@value #MAX_MANIFEST_LIST_BYTES} bytes at most), then at most
     * {@link IcebergRestHandler#MAX_MANIFESTS_PER_COMMIT} manifests, in
     * {@link IcebergRestHandler#MAX_COMMIT_CHECK} at most; beyond that, {@code BadRequestException}. BLOCKING.
     */
    void checkCurrentManifests(Tenant tenant, org.apache.iceberg.Table table) {
        checkManifests(table, List.of(locationOfNamespace(TenantSchemas.of(tenant))), this.maxManifestListBytes, this.maxManifests);
    }

    /** {@link #checkCurrentManifests}, each under one of these directories ({@code s3://…/}). */
    static void checkManifests(org.apache.iceberg.Table table, List<String> directories, long maxListBytes, int maxManifests) {
        org.apache.iceberg.Snapshot snapshot = table.currentSnapshot();
        if (snapshot == null) {
            return;
        }
        Instant deadline = Instant.now().plus(IcebergRestHandler.MAX_COMMIT_CHECK);
        String list = snapshot.manifestListLocation();
        if (list != null) {
            IcebergRestHandler.checkUnder(directories, list);
            long length = table.io().newInputFile(list).getLength();
            if (length > maxListBytes) {
                throw new org.apache.iceberg.exceptions.BadRequestException(
                        "Statistics refused: manifest list of %s bytes, at most %s are read", length, maxListBytes);
            }
        }
        List<org.apache.iceberg.ManifestFile> manifests = snapshot.allManifests(table.io());
        if (manifests.size() > maxManifests) {
            throw new org.apache.iceberg.exceptions.BadRequestException(
                    "Statistics refused: %s manifests, at most %s are read", manifests.size(), maxManifests);
        }
        for (org.apache.iceberg.ManifestFile manifest : manifests) {
            IcebergRestHandler.checkUnder(directories, manifest.path());
        }
        if (Instant.now().isAfter(deadline)) {
            throw new org.apache.iceberg.exceptions.BadRequestException(
                    "Statistics refused: the manifests could not be checked within %s", IcebergRestHandler.MAX_COMMIT_CHECK);
        }
    }

    // ── Registration and reverse reconciliation (ADR 0084 §5) ──────────────────────────────────

    /** A row of {@code iceberg_tables} in the JDBC catalog. */
    record JdbcTable(String namespace, String name, String metadataLocation) {
    }

    /**
     * JDBC → Polaris: every table of the JDBC catalog is registered with its current
     * {@code metadata_location} (steps 2 and 4.2). No data copied. A table already registered at the same location
     * is
     * left; at another location, it is re-registered ({@code overwrite}) if and only if
     * {@code overwrite} is true (step 4.2), otherwise counted as a failure. Polaris itself refuses a
     * metadata.json outside the table's directory, or a table outside its namespace (measured).
     */
    public Mono<Report> register(boolean overwrite) {
        requireEnabled();
        return Blocking.call(() -> {
            prepare();
            List<String> failures = new ArrayList<>();
            int registered = 0;
            int updated = 0;
            int unchanged = 0;
            Set<String> namespaces = new TreeSet<>();
            Map<String, String> owners = new LinkedHashMap<>();
            for (JdbcTable t : jdbcTables()) {
                try {
                    // Only t_<EXISTING tenant>, created like ensureTenantNamespace; its metadata under its location.
                    String tenantId = owners.computeIfAbsent(t.namespace(), ns -> StringUtils.defaultString(existingTenantOf(ns)));
                    if (tenantId.isEmpty()) {
                        failures.add(t.namespace() + "." + t.name() + ": namespace with no existing tenant (t_<tenant>), not registered");
                        continue;
                    }
                    IcebergRestHandler.checkUnder(locationOfNamespace(t.namespace()), t.metadataLocation());
                    namespaces.add(t.namespace());
                    namespaceBlocking(tenantId);
                    String current = this.client.metadataLocation(t.namespace(), t.name()).orElse(null);
                    if (current == null) {
                        this.client.registerTable(t.namespace(), t.name(), t.metadataLocation(), false);
                        registered++;
                    } else if (current.equals(t.metadataLocation())) {
                        unchanged++;
                    } else if (overwrite) {
                        this.client.registerTable(t.namespace(), t.name(), t.metadataLocation(), true);
                        updated++;
                    } else {
                        failures.add(t.namespace() + "." + t.name() + ": Polaris points to " + current + ", JDBC to " + t.metadataLocation());
                    }
                } catch (RuntimeException e) {
                    failures.add(t.namespace() + "." + t.name() + ": " + e.getMessage());
                }
            }
            Report r = new Report(namespaces.size(), 0, registered, updated, unchanged, failures);
            log.info("Polaris: registration from the JDBC catalog — {}", r);
            return r;
        });
    }

    /**
     * Polaris → JDBC (rollback, ADR 0084 §5 step 4): for each Polaris table, the row of
     * {@code iceberg_tables} takes its latest {@code metadata_location} (the old one moves to
     * {@code previous_metadata_location}); a table created after the switchover is added. Deletes
     * nothing. To be replayed with the flag on {@code jdbc}, writes frozen.
     */
    public Mono<Report> reverse() {
        requireEnabled();
        return Blocking.call(() -> {
            prepare();
            Map<String, String> jdbcLocations = new LinkedHashMap<>();
            for (JdbcTable t : jdbcTables()) {
                jdbcLocations.put(t.namespace() + "." + t.name(), t.metadataLocation());
            }
            List<String> failures = new ArrayList<>();
            int registered = 0;
            int updated = 0;
            int unchanged = 0;
            List<String> namespaces = this.client.listNamespaces();
            org.apache.iceberg.io.FileIO io = warehouseFileIO();
            try (Connection c = jdbcConnection()) {
                for (String ns : namespaces) {
                    // Nothing enters JDBC outside t_<existing tenant>.
                    if (existingTenantOf(ns) == null) {
                        failures.add(ns + ": namespace with no existing tenant, its tables are not copied");
                        continue;
                    }
                    for (String child : this.client.listChildNamespaces(ns)) {
                        failures.add(child.replace(PolarisClient.NS_SEP, ".") + ": sub-namespace, not copied into the JDBC catalog");
                    }
                    for (String table : this.client.listTables(ns)) {
                        try {
                            String pl = this.client.metadataLocation(ns, table).orElse(null);
                            String key = ns + "." + table;
                            if (pl == null) {
                                continue;
                            }
                            String jd = jdbcLocations.get(key);
                            if (pl.equals(jd)) {
                                unchanged++;
                                continue;
                            }
                            reverseGuard(io, ns, pl, jd);
                            if (jd == null) {
                                insertJdbc(c, ns, table, pl);
                                registered++;
                            } else {
                                updateJdbc(c, ns, table, pl, jd);
                                updated++;
                            }
                        } catch (RuntimeException | SQLException e) {
                            failures.add(ns + "." + table + ": " + e.getMessage());
                        }
                    }
                }
            }
            Report r = new Report(namespaces.size(), 0, registered, updated, unchanged, failures);
            log.info("Polaris: reverse reconciliation to the JDBC catalog — {}", r);
            return r;
        });
    }

    /**
     * What the reverse reconciliation refuses to write into the JDBC catalog: the facade, once restored,
     * would serve that metadata WITHOUT checks. The metadata.json, the table location and its
     * location properties are under that of the namespace; each snapshot AFTER the switchover
     * (absent from the JDBC metadata) goes through the facade's check, file by file (manifest
     * list, manifests, data, deletes, statistics). Any deviation throws: the row goes to
     * failure, never to write.
     */
    void reverseGuard(org.apache.iceberg.io.FileIO io, String ns, String pl, String jd) {
        String prefix = locationOfNamespace(ns);
        IcebergRestHandler.checkUnder(prefix, pl);
        org.apache.iceberg.TableMetadata m = org.apache.iceberg.TableMetadataParser.read(io, pl);
        IcebergRestHandler.checkUnder(prefix, m.location());
        m.properties().forEach((k, v) -> {
            if (IcebergRestHandler.LOCATION_PROPERTIES.contains(k) && v != null) {
                IcebergRestHandler.checkUnder(prefix, v);
            }
        });
        Set<Long> before = new java.util.HashSet<>();
        if (jd != null) {
            org.apache.iceberg.TableMetadataParser.read(io, jd).snapshots().forEach(x -> before.add(x.snapshotId()));
        }
        for (org.apache.iceberg.Snapshot snap : m.snapshots()) {
            if (!before.contains(snap.snapshotId())) {
                IcebergRestHandler.checkSnapshotFiles(io, snap, p -> IcebergRestHandler.checkUnder(prefix, p));
            }
        }
        m.statisticsFiles().stream().filter(f -> !before.contains(f.snapshotId()))
                .forEach(f -> IcebergRestHandler.checkUnder(prefix, f.path()));
        m.partitionStatisticsFiles().stream().filter(f -> !before.contains(f.snapshotId()))
                .forEach(f -> IcebergRestHandler.checkUnder(prefix, f.path()));
    }

    /**
     * The EXISTING tenant whose namespace is {@code ns} ({@code t_<id>}), or {@code null}. A
     * tenant identifier has neither uppercase nor "_" ({@code TenantManager.TENANT_ID}): the inverse of
     * {@link TenantSchemas#of} is exact, and verified. BLOCKING.
     */
    String existingTenantOf(String ns) {
        String id = tenantOfName(ns);
        if (id == null) {
            return null;
        }
        Tenant t = this.tenants.findTenantById(id).blockOptional(Duration.ofSeconds(30)).orElse(null);
        return t == null ? null : id;
    }

    /** The tenant identifier that the name {@code t_<id>} designates, or {@code null} (without looking it up). */
    static String tenantOfName(String ns) {
        if (ns == null || !ns.startsWith("t_") || ns.length() < 4) {
            return null;
        }
        String id = ns.substring(2).replace('_', '-');
        return TenantSchemas.of(id).equals(ns) ? id : null;
    }

    /** The FileIO that reads the metadata (reverse reconciliation, graal's catalog in rest mode); replaceable in tests. */
    private volatile org.apache.iceberg.io.FileIO fileIOOverride;

    private volatile org.apache.iceberg.io.FileIO warehouseIO;

    /**
     * The metadata Polaris wrote is read from the catalog storage, with Polaris's
     * account; failing keys, the facade's (same bucket on dev and prod).
     */
    private org.apache.iceberg.io.FileIO warehouseFileIO() {
        org.apache.iceberg.io.FileIO io = this.fileIOOverride;
        if (io != null) {
            return io;
        }
        PolarisSettings.Storage st = this.settings.storage();
        if (!st.credentialsPresent() || StringUtils.isBlank(st.internalEndpoint())) {
            return this.jdbc.io();
        }
        org.apache.iceberg.io.FileIO w = this.warehouseIO;
        if (w == null) {
            synchronized (this) {
                w = this.warehouseIO;
                if (w == null) {
                    Map<String, String> p = new LinkedHashMap<>();
                    p.put("s3.endpoint", st.internalEndpoint());
                    p.put("s3.path-style-access", "true");
                    p.put("s3.access-key-id", st.accessKey());
                    p.put("s3.secret-access-key", st.secretKey());
                    p.put("client.region", StringUtils.defaultIfBlank(st.region(), "us-east-1"));
                    p.put("http-client.type", "urlconnection");
                    w = org.apache.iceberg.CatalogUtil.loadFileIO("org.apache.iceberg.aws.s3.S3FileIO", p, null);
                    this.warehouseIO = w;
                }
            }
        }
        return w;
    }

    PolarisCatalog withFileIO(org.apache.iceberg.io.FileIO io) {
        this.fileIOOverride = io;
        return this;
    }

    String locationOfNamespace(String namespace) {
        return base() + namespace + "/";
    }

    List<JdbcTable> jdbcTables() {
        if (!this.jdbc.enabled()) {
            throw new FeatureDisabledException(IcebergCatalogs.FEATURE);
        }
        List<JdbcTable> out = new ArrayList<>();
        try (Connection c = jdbcConnection();
             PreparedStatement ps = c.prepareStatement("select table_namespace, table_name, metadata_location from iceberg_tables "
                     + "where catalog_name = ? and (iceberg_type is null or iceberg_type = 'TABLE') order by 1, 2")) {
            ps.setString(1, this.jdbc.settings.catalogName());
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    if (StringUtils.isNotBlank(rs.getString(3))) {
                        out.add(new JdbcTable(rs.getString(1), rs.getString(2), rs.getString(3)));
                    }
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("unreadable JDBC catalog: " + e.getMessage(), e);
        }
        return out;
    }

    /**
     * The PostgreSQL driver DIRECTLY, never {@code DriverManager}: the latter loads every driver on the
     * classpath, including Snowflake, which registers its shaded copy of BouncyCastle among the JCA providers
     * (same rule as {@code ReplicaClusterConfiguration}).
     */
    private Connection jdbcConnection() throws SQLException {
        IcebergSettings s = this.jdbc.settings;
        java.util.Properties p = new java.util.Properties();
        p.setProperty("user", StringUtils.defaultString(s.jdbcUser()));
        p.setProperty("password", StringUtils.defaultString(s.jdbcPassword()));
        Connection c = new org.postgresql.Driver().connect(s.jdbcUrl(), p);
        if (c == null) {
            throw new SQLException("JDBC catalog URL is not PostgreSQL: " + StringUtils.substringBefore(s.jdbcUrl(), "?"));
        }
        return c;
    }

    private void insertJdbc(Connection c, String ns, String table, String location) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("insert into iceberg_tables (catalog_name, table_namespace, table_name, "
                + "metadata_location, previous_metadata_location, iceberg_type) values (?, ?, ?, ?, null, 'TABLE')")) {
            ps.setString(1, this.jdbc.settings.catalogName());
            ps.setString(2, ns);
            ps.setString(3, table);
            ps.setString(4, location);
            ps.executeUpdate();
        }
    }

    /** CONDITIONAL update (the location that was read): a concurrent write makes the row fail, not get overwritten. */
    private void updateJdbc(Connection c, String ns, String table, String location, String previous) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("update iceberg_tables set metadata_location = ?, previous_metadata_location = ? "
                + "where catalog_name = ? and table_namespace = ? and table_name = ? and metadata_location = ?")) {
            ps.setString(1, location);
            ps.setString(2, previous);
            ps.setString(3, this.jdbc.settings.catalogName());
            ps.setString(4, ns);
            ps.setString(5, table);
            ps.setString(6, previous);
            if (ps.executeUpdate() != 1) {
                throw new SQLException("the row changed during the reconciliation");
            }
        }
    }
}
