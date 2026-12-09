package graal.systems.system.sql;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.net.DestinationPolicy;
import graal.systems.core.FeatureDisabledException;
import graal.systems.core.InternalException;
import graal.systems.core.Secret;
import graal.systems.core.Tenant;
import graal.systems.core.reactive.Blocking;
import graal.systems.system.*;
import graal.systems.system.adapter.DataWarehouseSqlAdapter;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.sql.*;
import java.time.Instant;
import java.util.*;

/**
 * Les moteurs SQL d'un entrepôt, en JDBC (ADR 0020, ADR 0021 D-O12).
 *
 * <h2>Trino de la plateforme</h2>
 * <p>Un entrepôt {@code trino} est le schéma {@code <catalogue>.t_<locataire>} du Trino déployé par le
 * chart. graal-api s'y authentifie par un jeton HS256 ({@link TrinoTokens}, HTTPS seulement : Trino
 * croit l'en-tête d'utilisateur en HTTP) et exécute les requêtes des locataires sous l'utilisateur
 * de SESSION {@code graal-query}, en lecture seule dans les règles du moteur.</p>
 *
 * <p><strong>L'isolation entre locataires est tenue ICI</strong> : les règles de fichier de Trino ne
 * savent pas lier un utilisateur à un schéma. Avant d'exécuter une lecture, l'adaptateur la fait
 * ANALYSER par Trino ({@code EXPLAIN (TYPE IO, FORMAT JSON)}) : ce sont les tables que le moteur
 * a réellement résolues — alias, vues, {@code WITH}, noms qualifiés ou non — et toute table hors du
 * schéma de l'entrepôt (y compris {@code information_schema}) fait refuser la requête. {@code SHOW
 * TABLES} et {@code SHOW COLUMNS} sont réécrits sur ce schéma, jamais un autre.</p>
 *
 * <h2>Moteurs externes</h2>
 * <p>JDBC direct avec les identifiants de l'entrepôt, connexion en {@code readOnly} dans une
 * transaction annulée à la fin. Un type dont le pilote n'est ni dans l'image ni fourni par l'exploitant
 * ({@link ExternalDrivers}, DB2) répond 501
 * {@code datawarehouse.driver.<type>} — jamais une {@code ClassNotFoundException} en 500.</p>
 */
@Slf4j
@Service
public class JdbcDataWarehouseSqlAdapter implements DataWarehouseSqlAdapter {

    public static final String QUERY_USER = "graal-query";
    public static final String METADATA_CATALOG = "catalog";
    public static final String METADATA_SCHEMA = "schema";

    private static final ObjectMapper JSON = JsonMapper.builder().build();

    private final String trinoUrl;
    private final String trinoTrustStore;
    private final String trinoVersion;
    private final String trinoCatalog;
    private final String jwtKey;
    private final String jwtIssuer;
    private final String jwtAudience;
    private final int timeoutSeconds;

    public JdbcDataWarehouseSqlAdapter(
            @Value("${graal.datawarehouse.trino.url:}") String trinoUrl,
            @Value("${graal.datawarehouse.trino.trust-store:}") String trinoTrustStore,
            @Value("${graal.datawarehouse.trino.version:}") String trinoVersion,
            @Value("${graal.datawarehouse.trino.catalog:iceberg}") String trinoCatalog,
            @Value("${graal.datawarehouse.trino.jwt-key:}") String jwtKey,
            @Value("${graal.datawarehouse.trino.issuer:graal-api}") String jwtIssuer,
            @Value("${graal.datawarehouse.trino.audience:trino}") String jwtAudience,
            @Value("${graal.datawarehouse.query.timeout-seconds:30}") int timeoutSeconds) {
        this.trinoUrl = StringUtils.trimToEmpty(trinoUrl);
        this.trinoTrustStore = StringUtils.trimToEmpty(trinoTrustStore);
        this.trinoVersion = StringUtils.trimToEmpty(trinoVersion);
        this.trinoCatalog = StringUtils.defaultIfBlank(trinoCatalog, "iceberg");
        this.jwtKey = jwtKey;
        this.jwtIssuer = jwtIssuer;
        this.jwtAudience = jwtAudience;
        this.timeoutSeconds = Math.max(1, timeoutSeconds);
    }

    /**
     * Les plages privées que l'exploitant ouvre aux connexions sortantes de graal-api
     * ({@code graal.connections.allowed-cidrs}, vide par défaut : fermé). Voir
     * {@link DestinationPolicy}. Par mutateur pour garder le constructeur des tests.
     */
    private DestinationPolicy destinations = DestinationPolicy.STRICT;

    /**
     * Un entrepôt GÉRÉ (ADR 0100, type {@code managed} sur un moteur JDBC externe) vit dans le namespace d'une
     * infrastructure fiable : son hôte est posé par le serveur, {@code <service>.<namespace>.svc}, et seul celui-là
     * passe ({@link DestinationPolicy#MANAGED}). Un entrepôt EXTERNE garde la règle stricte ou les plages de l'exploitant.
     */
    DestinationPolicy policyFor(DataWarehouse dataWarehouse) {
        if (DataWarehouseEngines.isDedicatedSqlEngine(dataWarehouse)
                || "managed".equals(dataWarehouse.getType()) && isManagedEngine(dataWarehouse)) {
            return DestinationPolicy.managed(managedServiceName(dataWarehouse.getId()), this::forbiddenManagedNamespace);
        }
        return this.destinations;
    }

    /**
     * The certificate graal generated for a MANAGED postgresql, mysql or mariadb (ADR 0100, follow-up of lot 1): graal-api
     * connects in verify-full against it alone. {@code null} for an external warehouse, and for a managed one created
     * before TLS until its next start (the row then has no certificate, the connection stays as in lot 1).
     */
    static String pinnedCertificate(DataWarehouse dataWarehouse) {
        if ("managed".equals(dataWarehouse.getType()) && isManagedEngine(dataWarehouse)
                && dataWarehouse.getOptions() instanceof graal.systems.system.ExternalDataWarehouseOptions o
                && StringUtils.isNotBlank(o.getTlsCertificate())) {
            return o.getTlsCertificate();
        }
        return null;
    }

    /** Same rule as DataWarehouseManager#isManagedDatabase: only postgresql, mysql and mariadb are deployed by graal. */
    private static boolean isManagedEngine(DataWarehouse dataWarehouse) {
        return dataWarehouse.getOptions() instanceof graal.systems.system.PostgreSQLOptions
                || dataWarehouse.getOptions() instanceof graal.systems.system.MySQLOptions
                || dataWarehouse.getOptions() instanceof graal.systems.system.MariaDBOptions;
    }

    /** The service graal deploys for a managed warehouse (same as KubernetesManagedDatabaseSchedulerAdapter#resourceName). */
    public static String managedServiceName(String dataWarehouseId) {
        return "dw-" + graal.systems.core.Utils.sig40(dataWarehouseId);
    }

    private graal.systems.k8s.NamespaceUtils namespaceUtils;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setNamespaceUtils(graal.systems.k8s.NamespaceUtils namespaceUtils) {
        this.namespaceUtils = namespaceUtils;
    }

    private boolean forbiddenManagedNamespace(String namespace) {
        if (this.namespaceUtils == null) {
            return namespace.startsWith("kube-");
        }
        return this.namespaceUtils.isPlatformOrSystemNamespace(namespace) || this.namespaceUtils.isRunNamespace(namespace);
    }

    @Value("${graal.connections.allowed-cidrs:}")
    void setAllowedCidrs(String cidrs) {
        this.destinations = DestinationPolicy.of(cidrs);
    }

    /**
     * ADR 0087 : Polaris. En mode {@code rest} ({@code graal.iceberg.catalog=rest}), Trino lit par Polaris
     * sous SON principal ({@code trino-catalog}) : l'utilisateur de session n'atteint pas le catalogue.
     * Rien ne change donc ici, sinon que le namespace d'un locataire est créé dans Polaris par graal-api
     * (propriété {@code graal.tenant}, rôles), par le port
     * {@link graal.systems.system.adapter.IcebergCatalogAccessAdapter} (Polaris l'implémente).
     */
    private org.springframework.beans.factory.ObjectProvider<graal.systems.system.adapter.IcebergCatalogAccessAdapter> restCatalog;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setRestCatalog(org.springframework.beans.factory.ObjectProvider<graal.systems.system.adapter.IcebergCatalogAccessAdapter> restCatalog) {
        this.restCatalog = restCatalog;
    }

    /** ADR 0117 (#446) : le DROP d'une sortie {@code replace} sur le Trino de la plateforme, en mode rest. */
    private org.springframework.beans.factory.ObjectProvider<graal.systems.system.adapter.IcebergTableDropAdapter> tableDrops;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setTableDrops(org.springframework.beans.factory.ObjectProvider<graal.systems.system.adapter.IcebergTableDropAdapter> tableDrops) {
        this.tableDrops = tableDrops;
    }

    /** Le compte d'écriture des Trino dédiés (ADR 0104, lot 2, D3) ; absent : pas de sortie {@code table} dédiée. */
    private org.springframework.beans.factory.ObjectProvider<graal.systems.system.adapter.EngineWriterCredentialsAdapter> writerCredentials;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setWriterCredentials(org.springframework.beans.factory.ObjectProvider<graal.systems.system.adapter.EngineWriterCredentialsAdapter> writerCredentials) {
        this.writerCredentials = writerCredentials;
    }

    /**
     * Le contrôle {@code EXPLAIN (TYPE IO)} (ADR 0029 §7) : TOUJOURS actif. {@code graal-query} lit tout le
     * catalogue, en mode {@code jdbc} comme en mode {@code rest} (Trino parle à Polaris sous un principal de
     * plateforme) : ce contrôle est la seule isolation entre locataires des requêtes SQL, jusqu'à ce que
     * graal-api serve lui-même le protocole OPA de Trino (ADR 0087 §5, étape 5).
     */
    boolean planCheckActive() {
        return true;
    }

    // ── Contrat du port ────────────────────────────────────────────────────────────────────────

    @Override
    public boolean isTrinoConfigured() {
        return !this.trinoUrl.isEmpty();
    }

    @Override
    public String trinoVersion() {
        return this.trinoVersion.isEmpty() ? "unknown" : this.trinoVersion;
    }

    @Override
    public String missingFeature(DataWarehouse dataWarehouse) {
        DataWarehouseOptions options = dataWarehouse.getOptions();
        if (DataWarehouseEngines.isDedicatedSqlEngine(dataWarehouse)) {
            // ADR 0100, lot 2: the Trino JDBC driver is in the image (the platform's Trino uses it).
            return null;
        }
        if (options instanceof TrinoOptions) {
            return isTrinoConfigured() ? null : "datawarehouse.trino";
        }
        String driver = ExternalJdbc.driver(options);
        // Dans l'image, ou fourni par l'exploitant dans graal.datawarehouse.drivers-dir (DB2, ADR 0094).
        if (driver == null || !ExternalDrivers.available(driver)) {
            return "datawarehouse.driver." + ExternalJdbc.type(options);
        }
        return null;
    }

    /** Le répertoire des pilotes fournis par l'exploitant (ADR 0094) : DB2, que l'image n'embarque pas. */
    @Value("${graal.datawarehouse.drivers-dir:" + ExternalDrivers.DEFAULT_DIR + "}")
    void setDriversDir(String directory) {
        ExternalDrivers.configure(directory);
    }

    /** Le schéma d'un locataire : {@link TenantSchemas#of}, partagé avec la façade REST Iceberg. */
    public static String tenantSchema(Tenant tenant) {
        return TenantSchemas.of(tenant);
    }

    // ADR 0104, lot 1 : plus de `provision` (CREATE SCHEMA dans le Trino de la plateforme, namespace Polaris du
    // locataire) — un Trino géré sans infrastructure est refusé en 501 `datawarehouse.trino-platform` par
    // DataWarehouseManager avant d'atteindre ce port. Les schémas existants se lisent toujours par leurs
    // métadonnées `catalog` / `schema` (METADATA_CATALOG, METADATA_SCHEMA), posées à leur création.

    @Override
    public Flux<Table> findTables(Tenant tenant, DataWarehouse dataWarehouse, Secret password) {
        SqlStatement show = new SqlStatement(SqlStatement.Kind.SHOW_TABLES, "SHOW TABLES", null, List.of(), null);
        return query(tenant, dataWarehouse, password, show, 0, 10_000)
                .flatMapMany(r -> Flux.fromIterable(r.getRows()))
                .map(row -> {
                    Table table = new Table();
                    // Avec une 2e colonne (schéma non déclaré), le nom est « schéma.table ».
                    String schema = row.size() > 1 && row.get(1) != null ? String.valueOf(row.get(1)) : null;
                    table.setName(schema == null ? String.valueOf(row.get(0)) : schema + "." + row.get(0));
                    return table;
                });
    }

    @Override
    public Mono<DataWarehouseQueryResult> query(Tenant tenant, DataWarehouse dataWarehouse, Secret password,
                                                SqlStatement statement, int page, int size) {
        if (DataWarehouseEngines.isDedicatedSqlEngine(dataWarehouse)) {
            // La génération du compte de lecture se relit AVANT de se connecter (ADR 0113, suite 2).
            return lakeReaders(tenant, dataWarehouse)
                    .flatMap(readers -> Blocking.call(() -> queryDedicated(tenant, dataWarehouse, password, statement, page, size, readers)));
        }
        if (dataWarehouse.getOptions() instanceof TrinoOptions) {
            return Blocking.call(() -> queryTrino(tenant, dataWarehouse, statement, page, size, QUERY_USER));
        }
        return Blocking.call(() -> queryExternal(dataWarehouse, password, statement, page, size));
    }

    @Override
    public Mono<DataWarehouseQueryResult> queryForJob(Tenant tenant, DataWarehouse dataWarehouse, Secret password,
                                                      SqlStatement statement, int maxRows, int timeoutSeconds) {
        if (statement.kind() != SqlStatement.Kind.SELECT) {
            return Mono.error(StandardErrorCodes.DATAWAREHOUSE_QUERY_FORBIDDEN.wrapAsException("a SQL job runs a SELECT"));
        }
        int timeout = Math.max(1, timeoutSeconds);
        if (DataWarehouseEngines.isDedicatedSqlEngine(dataWarehouse)) {
            return lakeReaders(tenant, dataWarehouse).flatMap(readers -> Blocking.call(() -> {
                long start = System.nanoTime();
                try {
                    return onLake(dataWarehouse, password, timeout, readers,
                            c -> page(c, statement.sql(), 0, maxRows, start, MAX_CELL_CHARS, JOB_MAX_CHARS, timeout));
                } catch (SQLException e) {
                    throw dedicatedFailure(dataWarehouse, e);
                }
            }));
        }
        if (dataWarehouse.getOptions() instanceof TrinoOptions) {
            return Blocking.call(() -> {
                long start = System.nanoTime();
                String schema = tenantSchema(tenant);
                try (Connection c = trinoConnection(schema, QUERY_USER, timeout)) {
                    if (planCheckActive()) {
                        checkTablesRead(c, statement.sql(), schema);
                    }
                    return page(c, statement.sql(), 0, maxRows, start, MAX_CELL_CHARS, JOB_MAX_CHARS, timeout);
                } catch (SQLException e) {
                    throw failure(dataWarehouse, e, schema);
                }
            });
        }
        return Blocking.call(() -> {
            long start = System.nanoTime();
            String feature = missingFeature(dataWarehouse);
            if (feature != null) {
                throw new FeatureDisabledException(feature);
            }
            String secret = password == null || password.getData() == null ? null
                    : new String(Base64.getDecoder().decode(password.getData()), StandardCharsets.UTF_8);
            try (Connection c = ExternalJdbc.connect(dataWarehouse.getId(), dataWarehouse.getOptions(), dataWarehouse.getUsername(), secret,
                    policyFor(dataWarehouse), pinnedCertificate(dataWarehouse))) {
                c.setAutoCommit(false);
                c.setReadOnly(true);
                try {
                    return page(c, statement.sql(), 0, maxRows, start, MAX_CELL_CHARS, JOB_MAX_CHARS, timeout);
                } finally {
                    c.rollback();
                }
            } catch (SQLException e) {
                throw failure(dataWarehouse, e);
            }
        });
    }

    /** Le plafond de caractères du résultat d'un job SQL exporté en fichier (tenu en mémoire). */
    static final long JOB_MAX_CHARS = 64L * 1024 * 1024;

    /** Une table cible : un identifiant SQL en minuscules, jamais un nom qualifié ni quoté par l'appelant. */
    public static final java.util.regex.Pattern TABLE_NAME = java.util.regex.Pattern.compile("[a-z_][a-z0-9_]{0,62}");

    @Override
    public Mono<Long> createTableAs(Tenant tenant, DataWarehouse dataWarehouse, SqlStatement statement,
                                    String table, boolean replace, int timeoutSeconds) {
        boolean dedicated = DataWarehouseEngines.isDedicatedTrino(dataWarehouse);
        if (!dedicated && !DataWarehouseEngines.isPlatformTrino(dataWarehouse)) {
            return Mono.error(StandardErrorCodes.INVALID_DEFINITION.wrapAsException("a table output needs the tenant's Trino"));
        }
        if (statement.kind() != SqlStatement.Kind.SELECT) {
            return Mono.error(StandardErrorCodes.DATAWAREHOUSE_QUERY_FORBIDDEN.wrapAsException("a SQL job runs a SELECT"));
        }
        if (table == null || !TABLE_NAME.matcher(table).matches()) {
            return Mono.error(StandardErrorCodes.INVALID_DEFINITION.wrapAsException("table must match " + TABLE_NAME.pattern()));
        }
        int timeout = Math.max(1, timeoutSeconds);
        if (dedicated) {
            graal.systems.system.adapter.EngineWriterCredentialsAdapter writer = this.writerCredentials == null ? null
                    : this.writerCredentials.getIfAvailable();
            if (writer == null) {
                return Mono.error(new FeatureDisabledException("datawarehouse.trino-iceberg"));
            }
            // La génération du compte d'écriture se relit AVANT de se connecter (ADR 0113, suite 2).
            return writer.writerPasswords(tenant, dataWarehouse.getId())
                    .flatMap(passwords -> passwords.isEmpty() ? Mono.<Long>error(new FeatureDisabledException("datawarehouse.trino-iceberg"))
                            : Blocking.call(() -> createTableAsOnDedicated(tenant, dataWarehouse, statement, table, replace, timeout, writer, passwords)));
        }
        String schema = tenantSchema(tenant);
        // ADR 0117 (#446) : en mode rest, Polaris refuse toute purge, et le DROP TABLE de Trino purge toujours sur un
        // catalogue REST. Le `replace` passe alors par graal-api : DROP sans purge chez Polaris, purge en file, bornée.
        graal.systems.system.adapter.IcebergTableDropAdapter drops = this.tableDrops == null ? null : this.tableDrops.getIfAvailable();
        boolean dropByGraal = replace && drops != null && drops.handlesDrops();
        // 1. La LECTURE est vérifiée sous l'utilisateur de session : tables lues toutes du schéma
        //    (plan IO et origine des colonnes), aucune sortie. TOUJOURS : l'écriture qui suit tourne
        //    sous graal-api, qui lit tout le catalogue. AVANT tout DROP : un refus ne supprime rien.
        Mono<Boolean> check = Blocking.call(() -> {
            try (Connection c = trinoConnection(schema, QUERY_USER, timeout)) {
                checkTablesRead(c, statement.sql(), schema);
                return Boolean.TRUE;
            } catch (SQLException e) {
                throw failure(dataWarehouse, e, schema);
            }
        });
        Mono<Void> drop = dropByGraal ? Mono.defer(() -> drops.dropTable(tenant, table, "job SQL, sortie replace")) : Mono.empty();
        return check.then(drop).then(Blocking.call(() -> {
            // 2. L'écriture, dans UNE table de CE schéma dont le nom est validé (graal-api compose
            //    l'instruction, jamais l'utilisateur), sous graal-api, propriétaire des schémas des
            //    locataires (graal-query est en lecture seule). Mode rest : Polaris borne en plus
            //    l'emplacement de la table à celui du namespace, pour tout principal (ADR 0087).
            String target = quote(this.trinoCatalog) + "." + quote(schema) + "." + quote(table);
            try (Connection w = trinoConnection(schema, null, timeout); Statement s = w.createStatement()) {
                s.setQueryTimeout(timeout);
                if (replace && !dropByGraal) {
                    s.execute("DROP TABLE IF EXISTS " + target);
                }
                long rows = s.executeLargeUpdate("CREATE TABLE " + target + " AS " + statement.sql());
                return Math.max(0, rows);
            } catch (SQLException e) {
                throw failure(dataWarehouse, e, schema);
            }
        }));
    }

    /**
     * La sortie {@code table} sur le Trino du locataire (ADR 0104, lot 2, D3), sous le compte {@code graal_writer} du
     * moteur : ses règles d'accès (rules.json) bornent lecture et écriture au schéma {@code t_<locataire>} du catalogue
     * {@code iceberg}, que Polaris borne à son tour (principal propre au moteur). Graal-api compose l'instruction ;
     * le nom de la table est validé ; {@code USE} fixe catalogue et schéma.
     */
    private long createTableAsOnDedicated(Tenant tenant, DataWarehouse dataWarehouse, SqlStatement statement, String table,
                                          boolean replace, int timeout, graal.systems.system.adapter.EngineWriterCredentialsAdapter writer,
                                          List<String> passwords) {
        String schema = tenantSchema(tenant);
        try {
            // Le premier ordre (USE) porte l'authentification : un refus d'authentification n'a rien écrit, le candidat suivant est sûr.
            return withCandidates(passwords, password -> {
                try (Connection w = dedicatedConnection(dataWarehouse, writer.writerUser(), secretOf(password), timeout);
                     Statement s = w.createStatement()) {
                    s.setQueryTimeout(timeout);
                    s.execute("USE " + quote(writer.catalog()) + "." + quote(schema));
                    if (replace) {
                        s.execute("DROP TABLE IF EXISTS " + quote(table));
                    }
                    return Math.max(0, s.executeLargeUpdate("CREATE TABLE " + quote(table) + " AS " + statement.sql()));
                }
            });
        } catch (SQLException e) {
            throw failure(dataWarehouse, e, schema);
        }
    }

    /** Un travail JDBC qui reçoit un mot de passe candidat. */
    @FunctionalInterface
    interface WithPassword<T> {
        T run(String password) throws SQLException;
    }

    /** Un travail JDBC sur une connexion ouverte. */
    @FunctionalInterface
    interface OnConnection<T> {
        T run(Connection connection) throws SQLException;
    }

    /**
     * Le travail sous le premier candidat ; un refus d'AUTHENTIFICATION (et lui seul) fait essayer le suivant (ADR 0113,
     * suite 2 : moteur en cours de redémarrage après une rotation, ou déployé avant). Toute autre erreur, ou le dernier
     * refus, remonte telle quelle.
     */
    static <T> T withCandidates(List<String> candidates, WithPassword<T> work) throws SQLException {
        if (candidates.isEmpty()) {
            throw new IllegalArgumentException("aucun mot de passe candidat");
        }
        for (int i = 0; ; i++) {
            try {
                return work.run(candidates.get(i));
            } catch (SQLException e) {
                if (i + 1 >= candidates.size() || !isAuthenticationFailure(e)) {
                    throw e;
                }
                log.warn("Moteur dédié : authentification refusée sous le candidat {} sur {}, essai du suivant (génération ancienne : moteur à faire tourner)", i + 1, candidates.size());
            }
        }
    }

    /** Le moteur a refusé l'AUTHENTIFICATION (HTTP 401 du client JDBC de Trino), cause comprise. */
    static boolean isAuthenticationFailure(SQLException e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            String message = StringUtils.defaultString(t.getMessage());
            if (message.contains("Authentication failed") || message.contains("Unauthorized")) {
                return true;
            }
        }
        return false;
    }

    private static Secret secretOf(String password) {
        Secret secret = new Secret();
        secret.setData(Base64.getEncoder().encodeToString(password.getBytes(StandardCharsets.UTF_8)));
        return secret;
    }

    // ── Trino de la plateforme ─────────────────────────────────────────────────────────────────

    private DataWarehouseQueryResult queryTrino(Tenant tenant, DataWarehouse dataWarehouse, SqlStatement statement, int page, int size,
                                                String sessionUser) {
        String schema = tenantSchema(tenant);
        long start = System.nanoTime();
        boolean check = planCheckActive();
        try (Connection c = trinoConnection(schema, sessionUser)) {
            String sql = switch (statement.kind()) {
                case SELECT -> {
                    if (check) {
                        checkTablesRead(c, statement.sql(), schema);
                    }
                    yield statement.sql();
                }
                case EXPLAIN -> {
                    if (check) {
                        checkTablesRead(c, statement.inner(), schema);
                    }
                    yield statement.sql();
                }
                case SHOW_TABLES -> "SHOW TABLES FROM " + quote(this.trinoCatalog) + "." + quote(schema)
                        + (statement.like() != null ? " LIKE " + literal(statement.like()) : "");
                case SHOW_COLUMNS -> "SHOW COLUMNS FROM " + quote(this.trinoCatalog) + "." + quote(schema) + "."
                        + quote(resolveTable(statement.table(), schema));
            };
            return page(c, sql, page, size, start);
        } catch (SQLException e) {
            throw failure(dataWarehouse, e, schema);
        }
    }

    /**
     * Refuse toute lecture d'une table hors du schéma de l'entrepôt, d'après l'analyse de Trino
     * lui-même. Une requête sans table ({@code SELECT 1}) passe ; une écriture (sortie) est refusée.
     *
     * <p>Deux analyses, parce qu'aucune ne suffit seule (mesuré sur Trino 483, fixtures de
     * {@code TrinoPlanCheckTest}) :</p>
     * <ol>
     *   <li>le plan {@code EXPLAIN (TYPE IO)} ({@link #checkPlan}) : les tables RÉELLEMENT lues,
     *       vues dépliées en leurs tables sous-jacentes ;</li>
     *   <li>la description de la sortie ({@code DESCRIBE OUTPUT}, par
     *       {@link PreparedStatement#getMetaData()}, {@link #checkOutputOrigins}) : le planificateur
     *       ÉLIMINE du plan une table qu'il sait ne pas avoir à lire ({@code WHERE false},
     *       {@code LIMIT 0}, branche de jointure vide). Le plan IO est alors vide et la requête
     *       rendait quand même les noms et types des colonnes d'un autre locataire. L'origine des
     *       colonnes, elle, est calculée AVANT l'optimisation.</li>
     * </ol>
     */
    void checkTablesRead(Connection c, String sql, String schema) throws SQLException {
        String plan;
        try (Statement s = c.createStatement()) {
            s.setQueryTimeout(this.timeoutSeconds);
            try (ResultSet rs = s.executeQuery("EXPLAIN (TYPE IO, FORMAT JSON) " + sql)) {
                plan = rs.next() ? rs.getString(1) : null;
            }
        }
        checkPlan(plan, this.trinoCatalog, schema);
        checkOutputOrigins(outputOrigins(c, sql), this.trinoCatalog, schema);
    }

    private List<ColumnOrigin> outputOrigins(Connection c, String sql) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setQueryTimeout(this.timeoutSeconds);
            ResultSetMetaData md = ps.getMetaData();
            if (md == null) {
                throw forbidden("the output of the query cannot be described");
            }
            List<ColumnOrigin> origins = new ArrayList<>(md.getColumnCount());
            for (int i = 1; i <= md.getColumnCount(); i++) {
                origins.add(new ColumnOrigin(md.getCatalogName(i), md.getSchemaName(i), md.getTableName(i)));
            }
            return origins;
        }
    }

    /** Les champs du plan {@code EXPLAIN (TYPE IO, FORMAT JSON)} de Trino 483 ({@code IoPlan}). */
    private static final Set<String> PLAN_FIELDS = Set.of("inputTableColumnInfos", "outputTable", "estimate");

    /**
     * Lit le plan {@code EXPLAIN (TYPE IO, FORMAT JSON)} : chaque table lue doit être du schéma.
     *
     * <p><strong>Échoue FERMÉ</strong> : un plan illisible, sans la liste des tables lues, d'un
     * champ inconnu (format d'une autre version de Trino) ou dont une entrée ne nomme pas son
     * catalogue, son schéma et sa table est REFUSÉ — on ne conclut jamais « aucune table lue » de
     * ce qu'on n'a pas su lire. Une table de métadonnées Iceberg ({@code "t$snapshots"},
     * {@code "t$files"}…) apparaît dans le schéma de sa table : acceptée pour une table du
     * locataire, refusée pour une autre.</p>
     */
    static void checkPlan(String planJson, String catalog, String schema) {
        JsonNode plan = readPlan(planJson);
        for (String field : plan.propertyNames()) {
            if (!PLAN_FIELDS.contains(field)) {
                throw forbidden("the query plan has an unexpected format");
            }
        }
        JsonNode output = plan.get("outputTable");
        if (output != null && !output.isNull()) {
            throw forbidden("the query writes a table");
        }
        JsonNode inputs = plan.get("inputTableColumnInfos");
        if (inputs == null || !inputs.isArray()) {
            throw forbidden("the query plan does not list the tables read");
        }
        for (JsonNode input : inputs) {
            JsonNode table = input.isObject() ? input.get("table") : null;
            JsonNode schemaTable = table != null && table.isObject() ? table.get("schemaTable") : null;
            String inCatalog = text(table, "catalog");
            String inSchema = text(schemaTable, "schema");
            String inTable = text(schemaTable, "table");
            if (inCatalog == null || inSchema == null || inTable == null) {
                throw forbidden("the query plan names a table without its catalog, schema or name");
            }
            if (!catalog.equals(inCatalog) || !schema.equals(inSchema)) {
                throw forbidden("the query reads a table outside this data warehouse");
            }
        }
    }

    /** L'origine d'une colonne de sortie, telle que la rend {@code DESCRIBE OUTPUT} ; vide si calculée. */
    record ColumnOrigin(String catalog, String schema, String table) {
    }

    /**
     * Chaque colonne de sortie qui vient d'une table doit venir d'une table du schéma. Une colonne
     * calculée ({@code SELECT 1}, {@code CAST(x AS …)}) n'a pas d'origine : acceptée. Une origine
     * partielle est refusée.
     *
     * <p>Limite connue : une requête dont la table voisine est éliminée par le planificateur et
     * qui ne la projette pas telle quelle (expression, erreur de type) dit encore si une table ou
     * une colonne d'un autre schéma EXISTE — jamais ses lignes. La fermer exige des règles d'accès
     * Trino par locataire (utilisateur de session par schéma), hors de cet adaptateur.</p>
     */
    static void checkOutputOrigins(List<ColumnOrigin> origins, String catalog, String schema) {
        for (ColumnOrigin o : origins) {
            boolean noCatalog = StringUtils.isBlank(o.catalog());
            boolean noSchema = StringUtils.isBlank(o.schema());
            boolean noTable = StringUtils.isBlank(o.table());
            if (noCatalog && noSchema && noTable) {
                continue;
            }
            if (noCatalog || noSchema || noTable || !catalog.equals(o.catalog()) || !schema.equals(o.schema())) {
                throw forbidden("the query reads a table outside this data warehouse");
            }
        }
    }

    private static JsonNode readPlan(String planJson) {
        if (planJson == null || planJson.isBlank()) {
            throw forbidden("the query plan is empty");
        }
        JsonNode plan;
        try {
            plan = JSON.readTree(planJson);
        } catch (JacksonException e) {
            throw forbidden("the query plan cannot be read");
        }
        if (plan == null || !plan.isObject()) {
            throw forbidden("the query plan cannot be read");
        }
        return plan;
    }

    /** Le texte non vide du champ {@code field} d'un objet JSON, sinon {@code null}. */
    private static String text(JsonNode parent, String field) {
        JsonNode node = parent != null && parent.isObject() ? parent.get(field) : null;
        return node != null && node.isString() && !node.stringValue().isBlank() ? node.stringValue() : null;
    }

    private static RuntimeException forbidden(String reason) {
        return StandardErrorCodes.DATAWAREHOUSE_QUERY_FORBIDDEN.wrapAsException(reason);
    }

    /** {@code t}, {@code <schéma>.t} ou {@code <catalogue>.<schéma>.t} — toujours CE schéma. */
    String resolveTable(List<String> parts, String schema) {
        if (parts.isEmpty() || parts.size() > 3
                || (parts.size() >= 2 && !parts.get(parts.size() - 2).equals(schema))
                || (parts.size() == 3 && !parts.get(0).equals(this.trinoCatalog))) {
            throw StandardErrorCodes.DATAWAREHOUSE_QUERY_FORBIDDEN.wrapAsException(
                    "the table must belong to this data warehouse");
        }
        return parts.get(parts.size() - 1);
    }

    private Connection trinoConnection(String schema, String sessionUser) throws SQLException {
        return trinoConnection(schema, sessionUser, this.timeoutSeconds);
    }

    private Connection trinoConnection(String schema, String sessionUser, int timeoutSeconds) throws SQLException {
        if (!isTrinoConfigured()) {
            throw new FeatureDisabledException("datawarehouse.trino");
        }
        URI uri = URI.create(this.trinoUrl);
        boolean https = "https".equalsIgnoreCase(uri.getScheme());
        int port = uri.getPort() > 0 ? uri.getPort() : (https ? 443 : 80);
        String url = "jdbc:trino://" + uri.getHost() + ":" + port + "/" + this.trinoCatalog + (schema != null ? "/" + schema : "");
        Properties p = new Properties();
        p.setProperty("user", TrinoTokens.PRINCIPAL);
        if (sessionUser != null) {
            p.setProperty("sessionUser", sessionUser);
        }
        p.setProperty("source", "graal-api");
        p.setProperty("accessToken", new TrinoTokens(this.jwtKey, this.jwtIssuer, this.jwtAudience).mint(Instant.now()));
        p.setProperty("SSL", Boolean.toString(https));
        if (https && !this.trinoTrustStore.isEmpty()) {
            p.setProperty("SSLVerification", "FULL");
            p.setProperty("SSLTrustStorePath", this.trinoTrustStore);
        }
        p.setProperty("sessionProperties", "query_max_run_time:" + timeoutSeconds + "s");
        DriverManager.setLoginTimeout(10);
        return DriverManager.getConnection(url, p);
    }

    // ── Moteurs SQL dédiés (ADR 0100, lot 2) ───────────────────────────────────────────────────

    /**
     * A dedicated Trino or Starburst: the WHOLE engine is the tenant's, so no schema check here — the engine itself
     * keeps the account read-only (file access control) and the statement was classified read-only before. HTTPS,
     * PASSWORD authentication under the NON-administrator account, certificate PINNED (chain and host name).
     */
    private DataWarehouseQueryResult queryDedicated(Tenant tenant, DataWarehouse dataWarehouse, Secret password, SqlStatement statement,
                                                    int page, int size, List<String> readers) {
        long start = System.nanoTime();
        try {
            return onLake(dataWarehouse, password, this.timeoutSeconds, readers, c -> switch (statement.kind()) {
                case SELECT, EXPLAIN -> page(c, statement.sql(), page, size, start);
                case SHOW_TABLES -> metadataTables(c, dataWarehouse.getOptions(), statement.like(), page, size, start);
                case SHOW_COLUMNS -> metadataColumns(c, dataWarehouse.getOptions(), statement.table(), page, size, start);
            });
        } catch (SQLException e) {
            throw dedicatedFailure(dataWarehouse, e);
        }
    }

    /**
     * Les mots de passe candidats du compte de LECTURE interne d'un Trino dédié ({@code graal_reader}), relus à chaque
     * requête (ADR 0113, suite 2) ; vide pour un autre moteur ou sans catalogue REST.
     */
    Mono<List<String>> lakeReaders(Tenant tenant, DataWarehouse dataWarehouse) {
        graal.systems.system.adapter.EngineWriterCredentialsAdapter creds = this.writerCredentials == null ? null
                : this.writerCredentials.getIfAvailable();
        if (creds == null || !DataWarehouseEngines.isDedicatedTrino(dataWarehouse)) {
            return Mono.just(List.of());
        }
        return creds.readerPasswords(tenant, dataWarehouse.getId()).defaultIfEmpty(List.of());
    }

    /**
     * Une LECTURE sur un moteur dédié. Sur un Trino dédié dont le catalogue {@code iceberg} est servi par graal, le compte de
     * l'utilisateur ({@code graal_ro}) n'a pas ce catalogue (revue du 2026-11-07) : graal-api lit le lac sous son compte
     * interne {@code graal_reader} (SELECT seul sur {@code t_<locataire>}, mot de passe dérivé de la génération courante,
     * jamais remis à personne ; {@link #withCandidates} sur un refus d'authentification). Les appelants ont vérifié
     * {@code /catalog/read} de l'utilisateur AVANT d'arriver ici (éditeur : {@code queryDataWarehouse} ; jobs :
     * {@code prepare}). Sans compte de lecture (pas de catalogue REST) ou autre moteur : le compte habituel.
     */
    private <T> T onLake(DataWarehouse dataWarehouse, Secret password, int timeout, List<String> readers, OnConnection<T> work)
            throws SQLException {
        if (readers.isEmpty()) {
            try (Connection c = dedicatedConnection(dataWarehouse, password, timeout)) {
                return work.run(c);
            }
        }
        graal.systems.system.adapter.EngineWriterCredentialsAdapter creds = this.writerCredentials.getIfAvailable();
        String user = creds == null ? graal.systems.system.adapter.DedicatedEngineCatalogAdapter.READER_USER : creds.readerUser();
        return withCandidates(readers, reader -> {
            try (Connection c = dedicatedConnection(dataWarehouse, user, secretOf(reader), timeout)) {
                return work.run(c);
            }
        });
    }

    /**
     * L'échec d'une requête sur un moteur dédié (2026-10-30, ADR 0100) : si le moteur DÉMARRE — son erreur le dit
     * ({@code SERVER_STARTING_UP}, {@code NO_NODES_AVAILABLE}) ou {@code /v1/info} répond {@code "starting":true} —,
     * 503 {@code DATAWAREHOUSE_STARTING} avec {@code Retry-After}, au lieu d'un 400 {@code DATAWAREHOUSE_QUERY_FAILED}
     * qui fait croire à une requête fausse. Sinon, l'échec ordinaire. La sonde ne part qu'APRÈS un échec, et
     * n'emporte aucun identifiant ({@code /v1/info} est public dans Trino).
     */
    RuntimeException dedicatedFailure(DataWarehouse dataWarehouse, SQLException e) {
        if (TrinoStartup.isStartupError(e) || engineStartingNow(dataWarehouse)) {
            log.info("Data warehouse {} is starting: query refused with 503 ({})", dataWarehouse.getId(), cleanMessage(e));
            return new graal.systems.core.ServiceUnavailableException(
                    StandardErrorCodes.DATAWAREHOUSE_STARTING.getError(dataWarehouse.getId(), TrinoStartup.RETRY_AFTER_SECONDS),
                    TrinoStartup.RETRY_AFTER_SECONDS);
        }
        return failure(dataWarehouse, e);
    }

    @Override
    public Mono<Boolean> engineStarting(DataWarehouse dataWarehouse) {
        if (!DataWarehouseEngines.isDedicatedSqlEngine(dataWarehouse)) {
            return Mono.just(false);
        }
        return Blocking.call(() -> engineStartingNow(dataWarehouse));
    }

    /**
     * {@code /v1/info} du coordinateur dit-il {@code "starting":true} ? Même hôte que le JDBC (politique de destination
     * des entrepôts gérés : {@code dw-<sig40 de CET id>.<namespace>.svc}), même certificat épinglé. Faux quand on ne
     * sait pas (pas de certificat, hôte refusé, coordinateur muet) : on ne masque pas l'état lu sur le cluster.
     * BLOQUANT.
     */
    boolean engineStartingNow(DataWarehouse dataWarehouse) {
        if (!(dataWarehouse.getOptions() instanceof ManagedDataWarehouseOptions options) || StringUtils.isBlank(options.getTlsCertificate())) {
            return false;
        }
        String host;
        try {
            host = policyFor(dataWarehouse).check(options.getHost());
        } catch (RuntimeException refused) { // RefusedDestinationException comprise
            return false;
        }
        int port = options.getPort() == null ? DataWarehouseEngines.DEDICATED_HTTPS_PORT : options.getPort();
        return TrinoStartup.probe(host, port, options.getTlsCertificate(), java.time.Duration.ofSeconds(3)).orElse(false);
    }

    Connection dedicatedConnection(DataWarehouse dataWarehouse, Secret password, int timeoutSeconds) throws SQLException {
        return dedicatedConnection(dataWarehouse, null, password, timeoutSeconds);
    }

    /** {@code user} : un autre compte que celui de l'entrepôt (le compte d'écriture du moteur), sinon {@code null}. */
    Connection dedicatedConnection(DataWarehouse dataWarehouse, String user, Secret password, int timeoutSeconds) throws SQLException {
        ManagedDataWarehouseOptions options = (ManagedDataWarehouseOptions) dataWarehouse.getOptions();
        String host;
        try {
            // Only dw-<sig40 of THIS id>.<namespace>.svc, in a namespace that is neither the platform's, nor the
            // run namespace, nor kube-*: a stored host pointing elsewhere is refused before the password leaves.
            host = policyFor(dataWarehouse).check(options.getHost());
        } catch (DestinationPolicy.RefusedDestinationException e) {
            throw StandardErrorCodes.DATAWAREHOUSE_INVALID.wrapAsException(e.getMessage());
        }
        int port = options.getPort() == null ? DataWarehouseEngines.DEDICATED_HTTPS_PORT : options.getPort();
        return dedicatedConnection(dataWarehouse, user, password, host, port, null, timeoutSeconds);
    }

    /**
     * {@code hostnameInCertificate}: only for a connection through a tunnel (the k3d proof, port-forward); in
     * production the host IS the name in the certificate.
     */
    Connection dedicatedConnection(DataWarehouse dataWarehouse, Secret password, String host, int port, String hostnameInCertificate,
                                   int timeoutSeconds) throws SQLException {
        return dedicatedConnection(dataWarehouse, null, password, host, port, hostnameInCertificate, timeoutSeconds);
    }

    Connection dedicatedConnection(DataWarehouse dataWarehouse, String user, Secret password, String host, int port,
                                   String hostnameInCertificate, int timeoutSeconds) throws SQLException {
        ManagedDataWarehouseOptions options = (ManagedDataWarehouseOptions) dataWarehouse.getOptions();
        if (StringUtils.isBlank(options.getTlsCertificate())) {
            throw StandardErrorCodes.DATAWAREHOUSE_UNAVAILABLE.wrapAsException(dataWarehouse.getId(), "no certificate");
        }
        if (password == null || password.getData() == null) {
            throw StandardErrorCodes.DATAWAREHOUSE_UNAVAILABLE.wrapAsException(dataWarehouse.getId(), "no password");
        }
        Properties p = new Properties();
        p.setProperty("user", user != null ? user
                : StringUtils.defaultIfBlank(dataWarehouse.getUsername(), DataWarehouseEngines.DEDICATED_USER));
        p.setProperty("password", new String(Base64.getDecoder().decode(password.getData()), StandardCharsets.UTF_8));
        p.setProperty("source", "graal-api");
        p.setProperty("SSL", "true");
        p.setProperty("SSLVerification", "FULL");
        p.setProperty("SSLTrustStorePath", PinnedCertificates.file(options.getTlsCertificate()).toString());
        if (hostnameInCertificate != null) {
            p.setProperty("hostnameInCertificate", hostnameInCertificate);
        }
        p.setProperty("sessionProperties", "query_max_run_time:" + Math.max(1, timeoutSeconds) + "s");
        DriverManager.setLoginTimeout(10);
        String url = "jdbc:trino://" + host + ":" + port + "/" + DataWarehouseEngines.DEDICATED_CATALOG;
        return DriverManager.getConnection(url, p);
    }

    // ── Moteurs externes ───────────────────────────────────────────────────────────────────────

    private DataWarehouseQueryResult queryExternal(DataWarehouse dataWarehouse, Secret password, SqlStatement statement, int page, int size) {
        String feature = missingFeature(dataWarehouse);
        if (feature != null) {
            throw new FeatureDisabledException(feature);
        }
        DataWarehouseOptions options = dataWarehouse.getOptions();
        long start = System.nanoTime();
        String secret = password == null || password.getData() == null ? null
                : new String(Base64.getDecoder().decode(password.getData()), StandardCharsets.UTF_8);
        try (Connection c = ExternalJdbc.connect(dataWarehouse.getId(), options, dataWarehouse.getUsername(), secret, policyFor(dataWarehouse),
                pinnedCertificate(dataWarehouse))) {
            // Lecture seule, dans une transaction annulée : pgjdbc n'applique `readOnly` qu'hors
            // auto-commit (`readOnlyMode=transaction`, son défaut).
            c.setAutoCommit(false);
            c.setReadOnly(true);
            try {
                return switch (statement.kind()) {
                    case SELECT, EXPLAIN -> page(c, statement.sql(), page, size, start);
                    case SHOW_TABLES -> metadataTables(c, options, statement.like(), page, size, start);
                    case SHOW_COLUMNS -> metadataColumns(c, options, statement.table(), page, size, start);
                };
            } finally {
                c.rollback();
            }
        } catch (SQLException e) {
            throw failure(dataWarehouse, e);
        }
    }

    private DataWarehouseQueryResult metadataTables(Connection c, DataWarehouseOptions options, String like, int page, int size, long start) throws SQLException {
        String schema = options instanceof ExternalDataWarehouseOptions e ? StringUtils.trimToNull(e.getSchema()) : null;
        List<List<Object>> rows = new ArrayList<>();
        java.sql.DatabaseMetaData md = c.getMetaData();
        String pattern = like == null ? "%" : like;
        if (md.storesUpperCaseIdentifiers()) {
            // 2026-10-27 : DB2, Snowflake et Oracle rangent les identifiants non quotés en MAJUSCULES — le
            // schéma « public » déclaré en minuscules est PUBLIC dans le catalogue, comme pour SHOW COLUMNS.
            schema = schema == null ? null : schema.toUpperCase(java.util.Locale.ROOT);
            pattern = pattern.toUpperCase(java.util.Locale.ROOT);
        }
        // Sans schéma déclaré (une base PostgreSQL gérée : raw, staging, marts), le nom seul est ambigu : la
        // 2e colonne « Schema » dit d'où vient la table (colonne 0 inchangée, SHOW TABLES reste compatible).
        boolean withSchema = schema == null;
        try (ResultSet rs = md.getTables(c.getCatalog(), schema, pattern, new String[]{"TABLE", "VIEW"})) {
            while (rs.next()) {
                if (withSchema) {
                    rows.add(Arrays.asList(rs.getString("TABLE_NAME"), rs.getString("TABLE_SCHEM")));
                } else {
                    rows.add(List.of(rs.getString("TABLE_NAME")));
                }
            }
        }
        List<DataWarehouseQueryResult.Column> columns = withSchema
                ? List.of(new DataWarehouseQueryResult.Column("Table", "varchar"), new DataWarehouseQueryResult.Column("Schema", "varchar"))
                : List.of(new DataWarehouseQueryResult.Column("Table", "varchar"));
        return fromRows(columns, rows, page, size, start);
    }

    private DataWarehouseQueryResult metadataColumns(Connection c, DataWarehouseOptions options, List<String> table, int page, int size, long start) throws SQLException {
        String schema = table.size() >= 2 ? table.get(table.size() - 2)
                : options instanceof ExternalDataWarehouseOptions e ? StringUtils.trimToNull(e.getSchema()) : null;
        List<List<Object>> rows = new ArrayList<>();
        // Lot L07 : Oracle range les identifiants non quotés en MAJUSCULES (DatabaseMetaData le dit) ;
        // `SHOW COLUMNS FROM items` doit y trouver ITEMS, comme le SQL de l'utilisateur le ferait.
        java.sql.DatabaseMetaData md = c.getMetaData();
        String name = table.get(table.size() - 1);
        if (md.storesUpperCaseIdentifiers()) {
            name = name.toUpperCase(java.util.Locale.ROOT);
            schema = schema == null ? null : schema.toUpperCase(java.util.Locale.ROOT);
        }
        try (ResultSet rs = md.getColumns(c.getCatalog(), schema, name, "%")) {
            while (rs.next()) {
                rows.add(Arrays.asList(rs.getString("COLUMN_NAME"), rs.getString("TYPE_NAME"),
                        "YES".equals(rs.getString("IS_NULLABLE")) ? "" : "not null", rs.getString("REMARKS")));
            }
        }
        return fromRows(List.of(new DataWarehouseQueryResult.Column("Column", "varchar"),
                new DataWarehouseQueryResult.Column("Type", "varchar"),
                new DataWarehouseQueryResult.Column("Extra", "varchar"),
                new DataWarehouseQueryResult.Column("Comment", "varchar")), rows, page, size, start);
    }

    // ── Pagination et valeurs ──────────────────────────────────────────────────────────────────

    /**
     * Exécute et rend la page {@code page} de {@code size} lignes. Le moteur n'est jamais laissé
     * produire plus que nécessaire : {@code setMaxRows} borne à la page demandée plus une ligne (qui
     * dit s'il en reste), et fermer l'instruction annule la requête côté moteur.
     */
    DataWarehouseQueryResult page(Connection c, String sql, int page, int size, long start) throws SQLException {
        return page(c, sql, page, size, start, MAX_CELL_CHARS, MAX_PAGE_CHARS);
    }

    /**
     * Plafonds de taille d'une page de résultat (dette 44, 2026-10-02) : {@code max-rows} bornait les
     * lignes, rien ne bornait une cellule ({@code varchar} de plusieurs Mo, {@code varbinary} en
     * base64) ni la page entière, tenue en mémoire par graal-api puis par la console. Une cellule
     * au-delà est coupée (suivie de « … »), une page au-delà s'arrête à la ligne précédente ; dans les
     * deux cas {@code truncated} est vrai.
     */
    static final int MAX_CELL_CHARS = 64 * 1024;
    static final long MAX_PAGE_CHARS = 8L * 1024 * 1024;

    DataWarehouseQueryResult page(Connection c, String sql, int page, int size, long start, int maxCell, long maxPage) throws SQLException {
        return page(c, sql, page, size, start, maxCell, maxPage, this.timeoutSeconds);
    }

    DataWarehouseQueryResult page(Connection c, String sql, int page, int size, long start, int maxCell, long maxPage, int timeoutSeconds) throws SQLException {
        try (Statement s = c.createStatement()) {
            s.setQueryTimeout(timeoutSeconds);
            long max = (long) (page + 1) * size + 1;
            s.setMaxRows(max > Integer.MAX_VALUE ? 0 : (int) max);
            try (ResultSet rs = s.executeQuery(sql)) {
                ResultSetMetaData md = rs.getMetaData();
                int n = md.getColumnCount();
                DataWarehouseQueryResult result = new DataWarehouseQueryResult();
                for (int i = 1; i <= n; i++) {
                    result.getColumns().add(new DataWarehouseQueryResult.Column(md.getColumnLabel(i), md.getColumnTypeName(i)));
                }
                long skip = (long) page * size;
                long seen = 0;
                long chars = 0;
                while (rs.next()) {
                    if (seen++ < skip) {
                        continue;
                    }
                    if (result.getRows().size() == size) {
                        result.setTruncated(true);
                        break;
                    }
                    List<Object> row = new ArrayList<>(n);
                    for (int i = 1; i <= n; i++) {
                        Object v = value(rs.getObject(i));
                        if (v instanceof String str && str.length() > maxCell) {
                            v = str.substring(0, maxCell) + "…";
                            result.setTruncated(true);
                        }
                        chars += v == null ? 4 : String.valueOf(v).length();
                        row.add(v);
                    }
                    if (chars > maxPage && !result.getRows().isEmpty()) {
                        // La page déborde : on s'arrête à la ligne précédente et on le dit.
                        result.setTruncated(true);
                        break;
                    }
                    result.getRows().add(row);
                }
                result.setPage(page);
                result.setSize(size);
                result.setElapsedMs((System.nanoTime() - start) / 1_000_000);
                return result;
            }
        }
    }

    private static DataWarehouseQueryResult fromRows(List<DataWarehouseQueryResult.Column> columns, List<List<Object>> rows, int page, int size, long start) {
        DataWarehouseQueryResult result = new DataWarehouseQueryResult();
        result.getColumns().addAll(columns);
        int from = (int) Math.min((long) page * size, rows.size());
        int to = (int) Math.min((long) from + size, rows.size());
        result.getRows().addAll(rows.subList(from, to));
        result.setTruncated(to < rows.size());
        result.setPage(page);
        result.setSize(size);
        result.setElapsedMs((System.nanoTime() - start) / 1_000_000);
        return result;
    }

    /** Une valeur JSON sûre : nombres et booléens tels quels, dates en ISO, octets en base64. */
    static Object value(Object v) {
        if (v == null || v instanceof String || v instanceof Boolean || v instanceof Integer || v instanceof Long
                || v instanceof Short || v instanceof Byte || v instanceof java.math.BigInteger) {
            return v;
        }
        if (v instanceof java.math.BigDecimal d) {
            return d;
        }
        if (v instanceof Double d) {
            return d.isNaN() || d.isInfinite() ? d.toString() : d;
        }
        if (v instanceof Float f) {
            return f.isNaN() || f.isInfinite() ? f.toString() : f.doubleValue();
        }
        if (v instanceof byte[] b) {
            return Base64.getEncoder().encodeToString(b);
        }
        if (v instanceof java.sql.Timestamp t) {
            return t.toLocalDateTime().toString();
        }
        if (v instanceof java.sql.Date d) {
            return d.toLocalDate().toString();
        }
        if (v instanceof java.sql.Time t) {
            return t.toLocalTime().toString();
        }
        if (v instanceof java.sql.Array a) {
            try {
                Object[] items = (Object[]) a.getArray();
                List<Object> out = new ArrayList<>(items.length);
                for (Object item : items) {
                    out.add(value(item));
                }
                return out;
            } catch (SQLException | ClassCastException e) {
                return String.valueOf(a);
            }
        }
        if (v instanceof List<?> l) {
            List<Object> out = new ArrayList<>(l.size());
            for (Object item : l) {
                out.add(value(item));
            }
            return out;
        }
        if (v instanceof Map<?, ?> m) {
            Map<String, Object> out = new LinkedHashMap<>();
            m.forEach((k, val) -> out.put(String.valueOf(k), value(val)));
            return out;
        }
        return String.valueOf(v);
    }

    // ── Erreurs ────────────────────────────────────────────────────────────────────────────────

    private RuntimeException failure(DataWarehouse dataWarehouse, SQLException e) {
        return failure(dataWarehouse, e, null);
    }

    private static final java.util.regex.Pattern NAMED = java.util.regex.Pattern.compile(
            "(?i)\\b(schema|catalog|table|view)\\s+'([^']+)'");

    /**
     * L'erreur du moteur nomme-t-elle un catalogue ou un schéma HORS de l'entrepôt ? Trino échoue sur
     * l'{@code EXPLAIN} AVANT le contrôle du plan quand l'objet n'existe pas, et son message
     * (« Schema 't_autre' does not exist ») disait alors si un locataire existe (dette 43, mesuré par
     * l'e2e live le 2026-10-02). Un tel message devient le refus UNIFORME, qu'il existe ou non.
     */
    static boolean namesOutside(String message, String catalog, String schema) {
        if (message == null || schema == null) {
            return false;
        }
        if (StringUtils.containsIgnoreCase(message, "Access Denied")) {
            return true;
        }
        java.util.regex.Matcher m = NAMED.matcher(message);
        while (m.find()) {
            String kind = m.group(1).toLowerCase(java.util.Locale.ROOT);
            String[] parts = m.group(2).split("\\.");
            if (kind.equals("catalog")) {
                if (!parts[0].equalsIgnoreCase(catalog)) {
                    return true;
                }
            } else if (kind.equals("schema")) {
                String sch = parts[parts.length - 1];
                String cat = parts.length > 1 ? parts[parts.length - 2] : catalog;
                if (!sch.equalsIgnoreCase(schema) || !cat.equalsIgnoreCase(catalog)) {
                    return true;
                }
            } else if (parts.length >= 2) {
                String sch = parts[parts.length - 2];
                String cat = parts.length >= 3 ? parts[parts.length - 3] : catalog;
                if (!sch.equalsIgnoreCase(schema) || !cat.equalsIgnoreCase(catalog)) {
                    return true;
                }
            }
        }
        return false;
    }

    private RuntimeException failure(DataWarehouse dataWarehouse, SQLException e, String schema) {
        if (namesOutside(e.getMessage(), this.trinoCatalog, schema)) {
            log.debug("Query on data warehouse {} names an object outside its schema", dataWarehouse.getId(), e);
            return forbidden("the query reads a table outside this data warehouse");
        }
        if (e instanceof SQLTimeoutException || StringUtils.containsIgnoreCase(e.getMessage(), "exceeded maximum time limit")
                || StringUtils.containsIgnoreCase(e.getMessage(), "Query exceeded")) {
            return StandardErrorCodes.DATAWAREHOUSE_QUERY_TIMEOUT.wrapAsException(this.timeoutSeconds);
        }
        if (e.getCause() instanceof InternalException ie) {
            return ie;
        }
        if (isConnectivity(e)) {
            return unavailable(dataWarehouse, e);
        }
        log.debug("Query failed on data warehouse {}", dataWarehouse.getId(), e);
        return StandardErrorCodes.DATAWAREHOUSE_QUERY_FAILED.wrapAsException(cleanMessage(e));
    }

    private static boolean isConnectivity(SQLException e) {
        String state = e.getSQLState();
        String message = StringUtils.defaultString(e.getMessage());
        return (state != null && state.startsWith("08"))
                || message.contains("Error executing query") && e.getCause() instanceof java.io.IOException
                || message.contains("Authentication failed") || message.contains("Unauthorized");
    }

    private RuntimeException unavailable(DataWarehouse dataWarehouse, SQLException e) {
        log.warn("Data warehouse {} unreachable: {}", dataWarehouse.getId(), e.getMessage());
        return StandardErrorCodes.DATAWAREHOUSE_UNAVAILABLE.wrapAsException(dataWarehouse.getId(), cleanMessage(e));
    }

    /** Le message du moteur, sans pile, borné : c'est ce que l'utilisateur doit lire pour corriger. */
    static String cleanMessage(SQLException e) {
        String m = StringUtils.defaultIfBlank(e.getMessage(), e.getClass().getSimpleName());
        m = m.replaceFirst("^Query failed \\([^)]*\\):\\s*", "");
        return StringUtils.abbreviate(m.strip(), 500);
    }

    static String quote(String identifier) {
        return "\"" + identifier.replace("\"", "\"\"") + "\"";
    }

    static String literal(String value) {
        return "'" + value.replace("'", "''") + "'";
    }
}
