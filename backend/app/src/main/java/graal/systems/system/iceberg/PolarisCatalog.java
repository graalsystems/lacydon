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
 * Apache Polaris, le catalogue Iceberg REST de la plateforme (ADR 0087), tel que graal-api l'administre.
 *
 * <h2>Ce que graal-api y tient</h2>
 * <ul>
 *   <li><strong>Le catalogue unique</strong> (type {@code INTERNAL}), base {@code s3://<bucket>/[<préfixe>/]} :
 *       les namespaces y tombent sur {@code t_<locataire>/}, le préfixe du catalogue JDBC (reprise sans
 *       copie). Profil S3 avec STS du RGW, {@code kmsUnavailable} (le RGW n'a pas de KMS : sans lui,
 *       Polaris demande {@code kms:DescribeKey}, que le STS rejette — mesuré). Polaris borne l'emplacement
 *       de toute table à celui de son namespace, PAR DÉFAUT : c'est ce qui ferme le critère rouge de
 *       l'ADR 0084 (mesuré, ADR 0087). Aucune surcharge {@code polaris.config.*} n'y survit, sauf la purge
 *       au DROP, COUPÉE ({@code false}, ADR 0117 : graal-api purge à la place de Polaris) : la réconciliation
 *       retire toute autre, journal ERREUR.</li>
 *   <li><strong>Un namespace par locataire</strong>, {@code t_<locataire>}, propriété {@code graal.tenant},
 *       emplacement CALCULÉ par Polaris (jamais choisi : un emplacement de namespace sur mesure est refusé
 *       par Polaris, mesuré) et vérifié ici.</li>
 *   <li><strong>La projection du RBAC</strong> : par locataire, trois rôles de catalogue ({@link Right})
 *       sur {@code t_<locataire>} et trois rôles de principal qui les portent ; chaque principal
 *       {@code <locataire>~<id>} reçoit les rôles de ses droits graal ({@code /catalog/read}, {@code /edit},
 *       {@code /delete}). Écrits À L'USAGE (émission d'un jeton de run), vérifiés par la réconciliation
 *       périodique, qui RETIRE un rôle dont le principal n'a plus le droit, ou que personne n'aurait dû
 *       poser. Le RBAC de graal reste la source ; graal-api est le seul administrateur de Polaris.</li>
 *   <li><strong>La plateforme</strong> : {@code trino-catalog} (le catalogue de Trino), rôle
 *       {@value #TRINO_ROLE}, {@code CATALOG_MANAGE_CONTENT} sur le catalogue. Trino ne parle pas à
 *       Polaris sous l'utilisateur de session : l'isolation des requêtes SQL reste le contrôle EXPLAIN de
 *       graal-api (ADR 0087 §5). La borne des emplacements vaut pour lui aussi (mesuré).</li>
 *   <li><strong>L'enregistrement</strong> des tables du catalogue JDBC ({@code register}, ADR 0084 §5
 *       étapes 2 et 4) et la <strong>réconciliation inverse</strong> (retour arrière : Polaris → JDBC).</li>
 * </ul>
 */
@Slf4j
public class PolarisCatalog implements graal.systems.system.adapter.IcebergCatalogAccessAdapter {

    /** Le client technique à qui l'émetteur rend un jeton (client_credentials), et aucun autre. */
    public static final String TRINO_CLIENT = "trino-catalog";
    /** Le rôle (de catalogue ET de principal) de Trino. */
    static final String TRINO_ROLE = "graal_trino";
    /** Le rôle de catalogue que Polaris crée avec chaque catalogue (celui de root) : graal ne le touche pas. */
    static final String CATALOG_ADMIN_ROLE = "catalog_admin";
    static final Duration GRANTS_TTL = Duration.ofSeconds(60);
    static final String TENANT_PROPERTY = "graal.tenant";
    /**
     * La seule surcharge de configuration du catalogue que graal pose. Jusqu'au 2026-11-12 : {@code true} (Trino purge au
     * DROP TABLE, mesuré). Depuis l'ADR 0117 (#446) : {@code false} — la purge de Polaris 1.8.0 épuise l'unique pool S3
     * du processus et met TOUS les locataires en 500 (mesuré). Polaris refuse donc toute purge (403), quel que soit le
     * client ; graal-api supprime la table sans purge et efface les fichiers lui-même ({@link IcebergTablePurges},
     * {@link IcebergPolarisRelay}), à débit plafonné. La réconciliation remet {@code false} si quelqu'un le change.
     */
    static final String DROP_WITH_PURGE = "polaris.config.drop-with-purge.enabled";
    static final String DROP_WITH_PURGE_VALUE = "false";
    static final String BASE_LOCATION = "default-base-location";
    /**
     * Les SEULES propriétés que le catalogue garde (revue de sécurité du lot Polaris, point 5) : une liste
     * BLANCHE, parce que Polaris 1.8.0 lit aussi des alias historiques sans préfixe
     * ({@code allow.overlapping.table.location}, {@code FeatureConfiguration#legacyCatalogConfig}) qui
     * rouvriraient le critère rouge sans porter {@code polaris.config.}.
     */
    static final Set<String> CATALOG_PROPERTIES = Set.of(BASE_LOCATION, DROP_WITH_PURGE);

    /**
     * Un droit graal sur le catalogue d'un locataire, et les privilèges Polaris de son rôle, posés sur
     * {@code t_<locataire>} (hérités par ses tables et sous-namespaces). Pas de
     * {@code NAMESPACE_WRITE_PROPERTIES} (la propriété {@code graal.tenant} n'est à personne), pas de
     * {@code NAMESPACE_DROP} (le namespace du locataire est à graal), aucun droit de gestion.
     *
     * <p><strong>Aucune écriture de VUE</strong> (revue de sécurité du lot Polaris, point 1) : tant que
     * l'isolation SQL entre locataires est le contrôle EXPLAIN de graal-api (ADR 0087 §5), une vue
     * redéfinie par un run ENTRE l'EXPLAIN et l'exécution ferait lire à {@code graal-query} la table d'un
     * autre locataire — Trino lit sous un principal de plateforme. Les vues reviendront avec le point de
     * décision OPA servi par graal-api (étape 5). Trino ne lit pas non plus les vues REST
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

        /** Le nom du rôle (de catalogue ET de principal) de ce droit sur le namespace {@code ns}. */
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
    /** Les locataires dont le namespace et les rôles sont prêts, dans ce processus. */
    private final Set<String> namespacesReady = ConcurrentHashMap.newKeySet();
    /**
     * Par {@code <locataire>/<principal>} : les droits DERNIÈREMENT projetés et leur échéance. Un usage ne
     * saute la projection que si les droits voulus sont ceux-là (revue de sécurité du lot Polaris, point 2).
     */
    private final Map<String, Projected> grantsFresh = new ConcurrentHashMap<>();

    record Projected(Set<Right> rights, Instant until) {
    }

    /**
     * @param issuer {@code null} sans clé de signature : Polaris ne croirait aucun jeton, rien n'est projeté
     * @param client {@code null} sans URL de Polaris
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

    /** Le client d'administration ({@code root}) ; {@code null} si Polaris n'est pas armé. */
    PolarisClient client() {
        requireEnabled();
        return this.client;
    }

    /** L'émetteur, {@code null} sans clé. */
    public IcebergOidcIssuer issuer() {
        return this.issuer;
    }

    /** Polaris joignable ET une clé pour lui parler. */
    @Override
    public boolean enabled() {
        return this.client != null && this.issuer != null;
    }

    /** Le drapeau de bascule : les runs et Trino sont sur Polaris. */
    @Override
    public boolean rest() {
        return this.settings.rest();
    }

    private void requireEnabled() {
        if (!enabled()) {
            throw new FeatureDisabledException("iceberg.polaris");
        }
    }

    // ── Amorce ─────────────────────────────────────────────────────────────────────────────────

    /** La base du catalogue : {@code s3://<bucket>/[<préfixe>/]}. */
    String base() {
        PolarisSettings.Storage st = this.settings.storage();
        String p = StringUtils.strip(StringUtils.defaultString(st.keyPrefix()), "/");
        return "s3://" + st.bucket() + "/" + (p.isEmpty() ? "" : p + "/");
    }

    /** Catalogue, droits de la plateforme. BLOQUANT, idempotent, mémorisé après succès. */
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
                    throw new IllegalStateException("Polaris : le catalogue « " + this.settings.catalog()
                            + " » n'existe pas et le profil de stockage est incomplet (bucket, rôle STS) — ADR 0087");
                }
                this.client.createCatalog(catalogRequest());
                log.info("Polaris : catalogue « {} » créé (base {}), {}", this.settings.catalog(), base(), s);
            } else {
                checkCatalog(catalog);
            }
            ensurePlatform();
            this.prepared = true;
        }
    }

    /** La requête de création du catalogue (ADR 0087) : aucune clé — Polaris prend celles de SON environnement. */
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
     * Le catalogue existait. Ses propriétés reprennent EXACTEMENT {@link #CATALOG_PROPERTIES} : toute autre
     * (une surcharge {@code polaris.config.*} ou son alias historique, qui rouvrirait le critère rouge) est
     * RETIRÉE, journal ERREUR. Un écart de la BASE ou des {@code allowedLocations} fait REFUSER l'amorce
     * (revue de sécurité du lot Polaris, point 6) : graal-api n'émet alors plus aucun jeton, plutôt que de
     * laisser naître des namespaces hors du préfixe attendu. {@code kmsUnavailable} faux est journalisé
     * (une panne d'émission, pas une fuite).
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
            throw new IllegalStateException("Polaris : le catalogue « " + this.settings.catalog() + " » diffère de la configuration : "
                    + drift + " — aucun jeton n'est émis tant qu'il n'est pas corrigé (ADR 0087, handoff catalogue-polaris)");
        }
        if (!removed.isEmpty() || !DROP_WITH_PURGE_VALUE.equals(props.path(DROP_WITH_PURGE).asString(""))) {
            this.client.updateCatalogProperties(catalog.path("entityVersion").asInt(), Map.of(BASE_LOCATION, base(), DROP_WITH_PURGE,
                    DROP_WITH_PURGE_VALUE));
            if (!removed.isEmpty()) {
                log.error("Polaris : propriétés retirées du catalogue « {} » (posées hors de graal) : {} — ADR 0087",
                        this.settings.catalog(), removed);
            }
        }
        if (!st.path("kmsUnavailable").asBoolean(false)) {
            log.error("Polaris : le catalogue « {} » a kmsUnavailable faux : le STS du RGW refusera les politiques avec kms:DescribeKey (ADR 0087)",
                    this.settings.catalog());
        }
    }

    /** Le principal de Trino, son rôle de principal, son rôle de catalogue et son seul droit. BLOQUANT. */
    void ensurePlatform() {
        ensureRole(TRINO_ROLE, Set.of(PolarisClient.Grant.onCatalog("CATALOG_MANAGE_CONTENT")));
        this.client.createPrincipal(TRINO_CLIENT);
        exactRoles(TRINO_CLIENT, Set.of(TRINO_ROLE));
    }

    /**
     * Un rôle de catalogue aux droits EXACTS {@code grants} et le rôle de principal du même nom qui le porte,
     * et lui seul. Un droit en trop est retiré EN CASCADE (y compris un droit posé sur une table ou une vue).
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
            log.error("Polaris : droits retirés du rôle {} (posés hors de graal) : {}", role, extra);
        }
        this.client.createPrincipalRole(role);
        List<String> carried = this.client.catalogRolesOf(role);
        if (!carried.contains(role)) {
            this.client.assignCatalogRole(role, role);
        }
        for (String other : carried) {
            if (!other.equals(role)) {
                this.client.revokeCatalogRole(role, other);
                log.error("Polaris : rôle de catalogue {} retiré du rôle de principal {} (posé hors de graal)", other, role);
            }
        }
    }

    /**
     * Les rôles de principal d'un principal deviennent EXACTEMENT {@code roles}. Rend le nombre de retraits.
     * Relu APRÈS écriture, une fois (revue de sécurité du lot Polaris, point 4) : deux répliques qui
     * projettent le même principal en même temps ne laissent pas un rôle que la dernière ne voulait pas.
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
            log.info("Polaris : rôles de {} — {} (étaient {})", principal, roles, before);
        }
        return removed;
    }

    // ── Namespaces ─────────────────────────────────────────────────────────────────────────────

    /** {@code s3://<bucket>/[<préfixe>/]t_<locataire>/} — le préfixe du catalogue JDBC (reprise sans copie). */
    String tenantLocation(String tenantId) {
        return locationOfNamespace(TenantSchemas.of(tenantId));
    }

    /** Le namespace du locataire et ses trois rôles, créés s'ils manquent. Rend le nom du namespace. */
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
                log.info("Polaris : namespace {} créé pour le locataire {}", ns, tenantId);
            } catch (PolarisClient.PolarisException e) {
                if (e.status() != 409) {
                    throw e;
                }
            }
            loaded = this.client.loadNamespace(ns).orElseThrow(() ->
                    new IllegalStateException("Polaris : namespace " + ns + " introuvable juste après sa création"));
        } else if (!tenantId.equals(loaded.path("properties").path(TENANT_PROPERTY).asString(""))) {
            // Namespace venu de l'enregistrement d'ombre ou de Trino (le nom seul est connu) : on le rattache.
            this.client.updateNamespaceProperties(ns, Map.of(TENANT_PROPERTY, tenantId));
        }
        String location = loaded.path("properties").path("location").asString("");
        if (!tenantLocation(tenantId).equals(StringUtils.appendIfMissing(location, "/"))) {
            log.error("Polaris : le namespace {} est à {} et non à {} — ses tables ne seraient pas reprises du catalogue JDBC (ADR 0087)",
                    ns, location, tenantLocation(tenantId));
        }
        ensureTenantRoles(ns);
        this.namespacesReady.add(tenantId);
        return ns;
    }

    /** Les trois rôles du namespace d'un locataire, droits exacts. BLOQUANT. */
    void ensureTenantRoles(String ns) {
        for (Right right : Right.values()) {
            Set<PolarisClient.Grant> grants = new LinkedHashSet<>();
            right.privileges.forEach(p -> grants.add(PolarisClient.Grant.onNamespace(ns, p)));
            ensureRole(right.role(ns), grants);
        }
    }

    // ── Projection du RBAC ─────────────────────────────────────────────────────────────────────

    /** Les droits qu'un principal tient du RBAC de graal sur le locataire (contexte Reactor courant). */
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
     * Le principal COURANT (contexte Reactor) : ses droits projetés sur le namespace du locataire, puis
     * son nom de principal Polaris, qui est aussi le {@code sub} de son jeton : {@code <locataire>~<identifiant>}.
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

    /** Écrit l'écart entre les rôles voulus et ceux du principal. Cache de {@link #GRANTS_TTL}. */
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

    /** Préfixe de l'identifiant du principal d'un Trino dédié : {@code engine-<entrepôt>} (ADR 0104, lot 2). */
    public static final String ENGINE_PREFIX = "engine-";

    /**
     * Les SEULS privilèges d'un moteur dédié (ADR 0113, suite 1), posés sur {@code t_<locataire>} et sur rien d'autre, par
     * un rôle PROPRE au moteur ({@link #engineRole}) que ne porte aucun jeton de graal : lire (comme {@code __read}),
     * créer et écrire des tables (le {@code CREATE TABLE AS} d'un job SQL {@code output=table}), et {@code TABLE_DROP}
     * ({@code mode=replace}). Ni {@code NAMESPACE_CREATE} (le moteur écrit dans le schéma du locataire, n'en crée pas),
     * ni droit de propriété, ni {@code CATALOG_MANAGE_CONTENT}. Le graal-api contrôle {@code /catalog/edit} et
     * {@code /catalog/delete} du LANCEUR avant d'écrire sous le compte du moteur.
     */
    static final List<String> ENGINE_PRIVILEGES = List.of("NAMESPACE_LIST", "NAMESPACE_READ_PROPERTIES", "TABLE_READ_DATA",
            "TABLE_CREATE", "TABLE_WRITE_DATA", "TABLE_DROP");

    /** Entre le namespace et l'entrepôt dans le nom du rôle d'un moteur : {@code t_<locataire>__engine-<entrepôt>}. */
    static final String ENGINE_ROLE_INFIX = "__" + ENGINE_PREFIX;

    public static String enginePrincipalId(String dwhId) {
        return ENGINE_PREFIX + dwhId;
    }

    /** Le rôle (de catalogue ET de principal) PROPRE au moteur de l'entrepôt {@code dwhId}, sur le namespace {@code ns}. */
    static String engineRole(String ns, String dwhId) {
        return ns + ENGINE_ROLE_INFIX + dwhId;
    }

    /** Les droits EXACTS du rôle d'un moteur : {@link #ENGINE_PRIVILEGES} sur {@code ns}, rien au niveau du catalogue. */
    static Set<PolarisClient.Grant> engineGrants(String ns) {
        Set<PolarisClient.Grant> grants = new LinkedHashSet<>();
        ENGINE_PRIVILEGES.forEach(p -> grants.add(PolarisClient.Grant.onNamespace(ns, p)));
        return grants;
    }

    /** Par {@code <locataire>/engine-<entrepôt>} : l'échéance de la dernière projection du moteur (création, jeton). */
    private final Map<String, Instant> enginesFresh = new ConcurrentHashMap<>();

    /**
     * Qui dit si l'entrepôt d'un Trino dédié existe encore et quelle est la génération de son secret (ADR 0113) : vide si
     * l'entrepôt n'existe plus. Sans annuaire posé, aucun entrepôt n'existe (un jeton de moteur n'est alors jamais accepté).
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

    /** Le locataire existe ET l'entrepôt de ce moteur aussi : sinon un jeton de moteur déjà émis ne vaut plus rien. */
    public Mono<Boolean> engineExists(String tenantId, String dwhId, Integer tokenGeneration) {
        // Un jeton émis sous une AUTRE génération du secret (rotation) ne vaut plus rien : sans revendication, refusé aussi.
        return this.tenants == null ? Mono.just(false)
                : this.tenants.findTenantById(tenantId)
                .flatMap(tenant -> this.engines.generation(tenant, dwhId))
                .map(current -> tokenGeneration != null && tokenGeneration.equals(current))
                .defaultIfEmpty(false);
    }

    /**
     * Crée (ou répare) le principal PROPRE à l'entrepôt, son rôle de catalogue aux droits EXACTS {@link #engineGrants} et
     * son rôle de principal du même nom ; le principal ne porte QUE ce rôle (plus les {@code t_<locataire>__read|edit}
     * partagés avec les jetons de graal, retirés ici s'il les tenait d'avant l'ADR 0113, suite 1). Idempotent ; une
     * projection récente ({@link #GRANTS_TTL}) n'est pas refaite (le point de jeton l'appelle à chaque émission).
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

    /** Le rôle du moteur (droits exacts), le principal, et ce rôle pour SEUL rôle du principal. Rend le nombre de retraits. BLOQUANT. */
    int ensureEngineBlocking(String tenantId, String ns, String dwhId) {
        String role = engineRole(ns, dwhId);
        String principal = IcebergOidcIssuer.subjectOf(tenantId, enginePrincipalId(dwhId));
        ensureRole(role, engineGrants(ns));
        this.client.createPrincipal(principal);
        int removed = exactRoles(principal, Set.of(role));
        // Le rôle du moteur n'est qu'à LUI : tout autre porteur (posé hors de graal) le perd.
        for (String holder : this.client.principalsOf(role)) {
            if (!holder.equals(principal)) {
                this.client.revokePrincipalRole(holder, role);
                removed++;
                log.error("Polaris : rôle {} du moteur retiré à {} (posé hors de graal)", role, holder);
            }
        }
        return removed;
    }

    /** Le moteur n'existe plus : son principal ne porte plus rien, son rôle (de catalogue et de principal) disparaît. BLOQUANT. */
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

    /** Retire les rôles, supprime le principal de l'entrepôt et son rôle propre ; absents : sans effet. */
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
     * Les moteurs d'un namespace, à la réconciliation : ceux que nomme un principal {@code <locataire>~engine-*} ou un rôle
     * {@code t_<locataire>__engine-*}. Entrepôt existant : rôle et principal réparés ({@link #ensureEngineBlocking}) —
     * c'est aussi la migration d'un moteur qui portait les rôles partagés ; entrepôt disparu : rôles retirés, rôle du
     * moteur supprimé ({@link #dropEngineBlocking}). Rend le nombre de retraits.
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
                            log.info("Polaris : moteur {} de {} sans entrepôt — rôles retirés, rôle {} supprimé", dwhId, tenant.getId(),
                                    engineRole(ns, dwhId));
                            return removed;
                        })))
                .reduce(0, Integer::sum);
    }

    /** Locataire SUPPRIMÉ : les rôles de ses moteurs disparaissent avec leurs affectations. Rend le nombre de rôles supprimés. */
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
     * L'appelant COURANT n'a plus de droit de lecture : ses rôles sont RETIRÉS tout de suite, sans attendre la
     * réconciliation (revue de sécurité du lot Polaris, point 3) — un jeton déjà émis cesse alors de valoir à
     * sa prochaine requête. Rien n'est créé pour un principal qui n'existe pas encore.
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

    // ── Réconciliation ─────────────────────────────────────────────────────────────────────────

    /** Bilan d'une passe de réconciliation ou d'enregistrement. */
    public record Report(int namespaces, int grantsRemoved, int registered, int updated, int unchanged, List<String> failures) {
    }

    /**
     * Le travail sur les TABLES d'une passe, piloté par drapeaux (ADR 0084 §5, aucune route) — en mode
     * {@code jdbc} seulement, Polaris n'étant pas encore maître :
     * <ul>
     *   <li>{@code reverse} (retour arrière) : Polaris → JDBC ({@link #reverse()}), seul — il l'emporte
     *       sur l'enregistrement, qui défairait son travail ;</li>
     *   <li>{@code shadow-register} : JDBC → Polaris ({@link #register(boolean)}), en ÉCRASANT ce que
     *       Polaris a fait avancer si la façade est gelée (étape 4.2 : le JDBC est la vérité à la bascule),
     *       sinon sans écraser (étape 2).</li>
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
     * La passe périodique (réplique leader) : le catalogue et les droits de la plateforme sont revérifiés ;
     * pour chaque namespace d'un locataire, ses rôles reprennent leurs droits exacts et les rôles de ses
     * principaux sont recalculés depuis le RBAC — un rôle dont le principal n'a plus le droit est RETIRÉ, un
     * principal d'un autre locataire perd le sien. Puis, en mode {@code jdbc} avec l'enregistrement d'ombre,
     * les tables JDBC sont (ré)enregistrées. Ne jette jamais : un échec est journalisé et compté.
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
                                        failures.add(ns + " : " + e.getMessage());
                                        log.warn("Polaris : réconciliation du namespace {} en échec : {}", ns, e.toString());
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

    /** Les retraits de {@link #checkPrincipals} de la passe en cours (une passe à la fois : réplique leader). */
    private volatile int foreignRolesRemoved;

    /**
     * Chaque principal de LOCATAIRE ({@code <locataire>~<id>}) ne garde que des rôles {@code t_<son locataire>__*}
     * (revue de sécurité du lot Polaris, point 8) : un autre rôle de principal (par exemple
     * {@code service_admin}) n'a pu être posé que par un administrateur de Polaris, et lui est RETIRÉ.
     * Rend le nombre de retraits. BLOQUANT.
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
            // Le principal d'un moteur porte aussi SON rôle, et aucun autre rôle de moteur.
            String id = principal.substring(sep + 1);
            if (id.startsWith(ENGINE_PREFIX) && id.length() > ENGINE_PREFIX.length()) {
                allowed.add(engineRole(ns, id.substring(ENGINE_PREFIX.length())));
            }
            for (String role : this.client.principalRolesOf(principal)) {
                if (!allowed.contains(role)) {
                    this.client.revokePrincipalRole(principal, role);
                    removed++;
                    log.error("Polaris : rôle {} retiré au principal de locataire {} (posé hors de graal)", role, principal);
                }
            }
        }
        return removed;
    }

    /**
     * Un rôle de catalogue que graal n'a pas posé (ni celui de Polaris, ni Trino, ni un droit d'un namespace
     * existant) est NOMMÉ en ERREUR, pas supprimé : seul un administrateur de Polaris a pu le créer.
     */
    void checkForeignRoles(List<String> namespaces) {
        Set<String> expected = new TreeSet<>(Set.of(CATALOG_ADMIN_ROLE, TRINO_ROLE));
        namespaces.forEach(ns -> {
            for (Right r : Right.values()) {
                expected.add(r.role(ns));
            }
        });
        // Le rôle d'un moteur ({@code t_<locataire>__engine-<entrepôt>}) est à graal ; un orphelin est retiré par reconcileEngines.
        List<String> foreign = this.client.catalogRoles().stream().filter(r -> !expected.contains(r))
                .filter(r -> namespaces.stream().noneMatch(ns -> r.startsWith(ns + ENGINE_ROLE_INFIX) && r.length() > (ns + ENGINE_ROLE_INFIX).length()))
                .toList();
        if (!foreign.isEmpty()) {
            log.error("Polaris : rôles de catalogue posés hors de graal sur « {} » : {} — à examiner (ADR 0087)", this.settings.catalog(), foreign);
        }
    }

    /**
     * Le locataire d'un namespace se déduit de son NOM ({@code t_<id>}, inverse exact de
     * {@link TenantSchemas#of}), jamais de la seule propriété {@code graal.tenant}, qu'un principal de
     * plateforme peut réécrire (revue de sécurité du lot Polaris, point 7) ; la propriété est remise si
     * elle diffère.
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
                                // Remise de la propriété SEULEMENT pour un locataire qui existe (POC k3d du
                                // 2026-10-23, D3) : un namespace d'un locataire inconnu n'est pas adopté.
                                if (repair) {
                                    log.error("Polaris : la propriété {} du namespace {} vaut « {} » — remise à {}", TENANT_PROPERTY, ns, property, tenantId);
                                    this.client.updateNamespaceProperties(ns, Map.of(TENANT_PROPERTY, tenantId));
                                }
                                ensureTenantRoles(ns);
                                return Boolean.TRUE;
                            })
                                    // Les moteurs AVANT les rôles partagés : un moteur qui les portait (avant l'ADR 0113,
                                    // suite 1) a déjà le sien quand revokeStale les lui retire.
                                    .then(reconcileEngines(tenant, ns))
                                    .flatMap(engineRemovals -> revokeStale(tenant.getId(), ns, tenant).map(n -> n + engineRemovals)))
                            // Locataire SUPPRIMÉ : plus aucun principal ne garde un rôle sur son namespace.
                            .switchIfEmpty(Mono.defer(() -> dropEngineRoles(ns).then(revokeStale(tenantId, ns, null))));
                });
    }

    /**
     * Pour chaque rôle de principal du namespace : chaque principal qui le porte doit être un principal de
     * CE locataire, qui tient encore le droit dans graal ; sinon le rôle lui est RETIRÉ. {@code tenant}
     * {@code null} : le locataire n'existe plus, tout part.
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
                                    // Un moteur ne porte AUCUN rôle partagé (ADR 0113, suite 1) : le sien, posé par reconcileEngines.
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
                                    log.info("Polaris : rôle {} retiré à {} ({})", e.getKey().role(ns), p,
                                            tenant == null ? "locataire disparu" : p.startsWith(prefix) ? "droit perdu dans graal" : "principal d'un autre locataire");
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
     * Les droits d'un principal désigné par son seul identifiant : il est évalué comme UTILISATEUR
     * (groupes compris) puis comme IDENTITÉ (jeton client, {@code azp}) — un identifiant n'est l'un que
     * s'il n'est pas l'autre (UUID). Aucun des deux n'est administrateur de la plateforme.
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

    // ── Lecture pour le catalogue de graal (mode rest) ─────────────────────────────────────────

    /**
     * Au plus {@code max} tables du namespace du locataire, telles que Polaris les sert ({@code loadTable} :
     * les métadonnées, jamais les données) — le catalogue de graal les lit ainsi en mode {@code rest}.
     * BLOQUANT. Une table illisible est rendue par son seul nom (nommée dans le journal) : la
     * synchronisation du catalogue la garde, sans colonnes, au lieu de la marquer {@code dropped} ; une
     * table disparue entre la liste et la lecture est sautée.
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
                log.warn("Polaris : table {}.{} illisible pour le catalogue de graal : {}", ns, table, e.getMessage());
                out.add(tools.jackson.databind.node.JsonNodeFactory.instance.objectNode().put("graal-table-name", table));
            }
        }
        return out;
    }

    /**
     * La table {@code name} du namespace du locataire, telle que Polaris la pointe, en LECTURE SEULE : son
     * fichier de métadonnées relu sur le stockage — la fiche, l'historique et les statistiques du catalogue
     * de graal en mode {@code rest} (la liste passe par {@link #tenantTables}). {@code null} si la table
     * n'existe pas. Le fichier de métadonnées, l'emplacement de la table et ses propriétés d'emplacement
     * sont sous celui du namespace, sinon {@code ForbiddenException} : graal-api lit avec le compte du
     * catalogue, jamais hors du préfixe du locataire (Polaris le borne déjà ; on ne se fie pas à lui seul).
     * BLOQUANT.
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
     * Au-delà, la liste de manifestes n'est pas lue (revue de sécurité de 6821dfd2) : 16 Mio couvrent
     * largement {@link IcebergRestHandler#MAX_MANIFESTS_PER_COMMIT} entrées.
     */
    static final long MAX_MANIFEST_LIST_BYTES = 16L * 1024 * 1024;
    /** Les bornes de {@link #checkCurrentManifests} ; abaissées par les tests seulement. */
    long maxManifestListBytes = MAX_MANIFEST_LIST_BYTES;
    int maxManifests = IcebergRestHandler.MAX_MANIFESTS_PER_COMMIT;

    /**
     * Avant que les statistiques ne lisent les manifestes de l'instantané COURANT : la liste de
     * manifestes et chaque manifeste (données ET suppressions) sont sous l'emplacement du namespace du
     * locataire. En mode {@code rest}, la façade ne contrôle plus les commits fichier par fichier ;
     * graal-api, qui lit avec le compte du catalogue, ne relit donc jamais le manifeste d'un autre
     * locataire (ses bornes min/max), quoi qu'un commit ait pointé. Les fichiers de données ne sont pas
     * lus. Bornes de la façade (revue de sécurité de 6821dfd2) : la taille de la liste est lue AVANT
     * elle ({@value #MAX_MANIFEST_LIST_BYTES} octets au plus), puis au plus
     * {@link IcebergRestHandler#MAX_MANIFESTS_PER_COMMIT} manifestes, en
     * {@link IcebergRestHandler#MAX_COMMIT_CHECK} au plus ; au-delà, {@code BadRequestException}. BLOQUANT.
     */
    void checkCurrentManifests(Tenant tenant, org.apache.iceberg.Table table) {
        org.apache.iceberg.Snapshot snapshot = table.currentSnapshot();
        if (snapshot == null) {
            return;
        }
        Instant deadline = Instant.now().plus(IcebergRestHandler.MAX_COMMIT_CHECK);
        String prefix = locationOfNamespace(TenantSchemas.of(tenant));
        String list = snapshot.manifestListLocation();
        if (list != null) {
            IcebergRestHandler.checkUnder(prefix, list);
            long length = table.io().newInputFile(list).getLength();
            if (length > this.maxManifestListBytes) {
                throw new org.apache.iceberg.exceptions.BadRequestException(
                        "Statistics refused: manifest list of %s bytes, at most %s are read", length, this.maxManifestListBytes);
            }
        }
        List<org.apache.iceberg.ManifestFile> manifests = snapshot.allManifests(table.io());
        if (manifests.size() > this.maxManifests) {
            throw new org.apache.iceberg.exceptions.BadRequestException(
                    "Statistics refused: %s manifests, at most %s are read", manifests.size(), this.maxManifests);
        }
        for (org.apache.iceberg.ManifestFile manifest : manifests) {
            IcebergRestHandler.checkUnder(prefix, manifest.path());
        }
        if (Instant.now().isAfter(deadline)) {
            throw new org.apache.iceberg.exceptions.BadRequestException(
                    "Statistics refused: the manifests could not be checked within %s", IcebergRestHandler.MAX_COMMIT_CHECK);
        }
    }

    // ── Enregistrement et réconciliation inverse (ADR 0084 §5) ─────────────────────────────────

    /** Une ligne de {@code iceberg_tables} du catalogue JDBC. */
    record JdbcTable(String namespace, String name, String metadataLocation) {
    }

    /**
     * JDBC → Polaris : chaque table du catalogue JDBC est enregistrée avec son {@code metadata_location}
     * courant (étapes 2 et 4.2). Aucune donnée copiée. Une table déjà enregistrée au même emplacement est
     * laissée ; à un autre emplacement, elle est ré-enregistrée ({@code overwrite}) si et seulement si
     * {@code overwrite} vaut vrai (étape 4.2), sinon comptée en échec. Polaris refuse lui-même un
     * metadata.json hors du répertoire de la table, ou une table hors de son namespace (mesuré).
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
                    // Seulement t_<locataire EXISTANT>, créé comme ensureTenantNamespace ; ses métadonnées sous son emplacement.
                    String tenantId = owners.computeIfAbsent(t.namespace(), ns -> StringUtils.defaultString(existingTenantOf(ns)));
                    if (tenantId.isEmpty()) {
                        failures.add(t.namespace() + "." + t.name() + " : namespace sans locataire existant (t_<locataire>), non enregistrée");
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
                        failures.add(t.namespace() + "." + t.name() + " : Polaris pointe " + current + ", le JDBC " + t.metadataLocation());
                    }
                } catch (RuntimeException e) {
                    failures.add(t.namespace() + "." + t.name() + " : " + e.getMessage());
                }
            }
            Report r = new Report(namespaces.size(), 0, registered, updated, unchanged, failures);
            log.info("Polaris : enregistrement depuis le catalogue JDBC — {}", r);
            return r;
        });
    }

    /**
     * Polaris → JDBC (retour arrière, ADR 0084 §5 étape 4) : pour chaque table de Polaris, la ligne de
     * {@code iceberg_tables} prend son dernier {@code metadata_location} (l'ancien passe en
     * {@code previous_metadata_location}) ; une table créée après la bascule y est ajoutée. Ne supprime
     * rien. À rejouer drapeau à {@code jdbc}, écritures gelées.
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
                    // Rien n'entre dans le JDBC hors de t_<locataire existant>.
                    if (existingTenantOf(ns) == null) {
                        failures.add(ns + " : namespace sans locataire existant, ses tables ne sont pas recopiées");
                        continue;
                    }
                    for (String child : this.client.listChildNamespaces(ns)) {
                        failures.add(child.replace(PolarisClient.NS_SEP, ".") + " : sous-namespace, non recopié dans le catalogue JDBC");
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
                            failures.add(ns + "." + table + " : " + e.getMessage());
                        }
                    }
                }
            }
            Report r = new Report(namespaces.size(), 0, registered, updated, unchanged, failures);
            log.info("Polaris : réconciliation inverse vers le catalogue JDBC — {}", r);
            return r;
        });
    }

    /**
     * Ce que la réconciliation inverse refuse d'écrire dans le catalogue JDBC : la façade, rétablie,
     * servirait ces métadonnées SANS contrôle. Le metadata.json, l'emplacement de la table et ses
     * propriétés d'emplacement sont sous celui du namespace ; chaque snapshot POSTÉRIEUR à la bascule
     * (absent des métadonnées du JDBC) passe le contrôle de la façade, fichier par fichier (liste de
     * manifestes, manifestes, données, suppressions, statistiques). Tout écart lève : la ligne va en
     * échec, jamais en écriture.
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
     * Le locataire EXISTANT dont {@code ns} est le namespace ({@code t_<id>}), ou {@code null}. Un
     * identifiant de locataire n'a ni majuscule ni « _ » ({@code TenantManager.TENANT_ID}) : l'inverse de
     * {@link TenantSchemas#of} est exact, et vérifié. BLOQUANT.
     */
    String existingTenantOf(String ns) {
        String id = tenantOfName(ns);
        if (id == null) {
            return null;
        }
        Tenant t = this.tenants.findTenantById(id).blockOptional(Duration.ofSeconds(30)).orElse(null);
        return t == null ? null : id;
    }

    /** L'identifiant de locataire que désigne le nom {@code t_<id>}, ou {@code null} (sans le chercher). */
    static String tenantOfName(String ns) {
        if (ns == null || !ns.startsWith("t_") || ns.length() < 4) {
            return null;
        }
        String id = ns.substring(2).replace('_', '-');
        return TenantSchemas.of(id).equals(ns) ? id : null;
    }

    /** Le FileIO qui lit les métadonnées (réconciliation inverse, catalogue de graal en mode rest) ; remplaçable en test. */
    private volatile org.apache.iceberg.io.FileIO fileIOOverride;

    private volatile org.apache.iceberg.io.FileIO warehouseIO;

    /**
     * Les métadonnées que Polaris a écrites se lisent sur le stockage du catalogue, avec le compte de
     * Polaris ; à défaut de clés, celui de la façade (même bucket sur dev et prod).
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
            throw new IllegalStateException("catalogue JDBC illisible : " + e.getMessage(), e);
        }
        return out;
    }

    /**
     * Le pilote PostgreSQL DIRECTEMENT, jamais {@code DriverManager} : celui-ci charge tous les pilotes du
     * classpath, dont Snowflake, qui inscrit sa copie ombrée de BouncyCastle parmi les fournisseurs JCA
     * (même règle que {@code ReplicaClusterConfiguration}).
     */
    private Connection jdbcConnection() throws SQLException {
        IcebergSettings s = this.jdbc.settings;
        java.util.Properties p = new java.util.Properties();
        p.setProperty("user", StringUtils.defaultString(s.jdbcUser()));
        p.setProperty("password", StringUtils.defaultString(s.jdbcPassword()));
        Connection c = new org.postgresql.Driver().connect(s.jdbcUrl(), p);
        if (c == null) {
            throw new SQLException("URL du catalogue JDBC non PostgreSQL : " + StringUtils.substringBefore(s.jdbcUrl(), "?"));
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

    /** Mise à jour CONDITIONNELLE (l'emplacement lu) : une écriture concurrente fait échouer la ligne, pas l'écraser. */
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
                throw new SQLException("la ligne a changé pendant la réconciliation");
            }
        }
    }
}
