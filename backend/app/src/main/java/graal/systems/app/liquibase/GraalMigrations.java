package graal.systems.app.liquibase;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import liquibase.integration.spring.SpringLiquibase;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.context.ResourceLoaderAware;
import org.springframework.core.io.Resource;
import org.springframework.core.io.ResourceLoader;
import org.springframework.core.io.support.ResourcePatternUtils;

import javax.sql.DataSource;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Runs the Liquibase migrations, <strong>one changelog per schema</strong>, at startup.
 *
 * <h2>Why this class exists</h2>
 * <p>Measurement made while bringing the platform up on k3d: after {@code graal-api} started, the
 * {@code graal} database contained <strong>0 {@code s_*} schema and 0 application table</strong>. No
 * authenticated API call could therefore succeed — no {@code tenant} table, no issuer
 * resolution, no RBAC. Three combined causes:</p>
 * <ol>
 *   <li>{@code spring.liquibase.enabled: false}: Boot's auto-configuration is switched off;</li>
 *   <li>{@code ProtectedLiquibaseConfiguration} is under
 *       {@code @ConditionalOnProperty("spring.liquibase.ensure.enabled")}, a property that
 *       <strong>nothing sets</strong>;</li>
 *   <li>and even if enabled, it would have had <strong>no JDBC DataSource</strong>: the monolith
 *       only has an R2DBC connection, and Liquibase is JDBC.</li>
 * </ol>
 *
 * <h2>Why this is not Boot's auto-configuration</h2>
 * <p>{@code LiquibaseAutoConfiguration} builds <strong>one</strong> {@code SpringLiquibase}, hence
 * a single changelog and a single schema. graal has <strong>nine</strong> of them, one per service, with
 * different {@code default-schema} and {@code liquibase-schema} — this is the "schema per service"
 * that the plan explicitly keeps. {@code spring.liquibase.enabled} therefore stays {@code false}
 * <em>on purpose</em>: it is not "migrations are switched off", it is "it is not Boot that
 * runs them".</p>
 *
 * <h2>The schemas</h2>
 * <p>Liquibase writes its {@code DATABASECHANGELOG} table in {@code liquibaseSchema}: that schema
 * must exist <strong>beforehand</strong>. Only one changelog of the legacy code carries a
 * {@code CREATE SCHEMA} (firewall), and it is under the {@code local} context. Locally,
 * {@code dev/postgres/init/} creates them; on a cluster, with a database provided by the Zalando
 * operator, <strong>nobody</strong> creates them. So we create them here, with
 * {@code CREATE SCHEMA IF NOT EXISTS}, idempotent, before any migration.</p>
 *
 * <h2>Never a purge</h2>
 * <p>{@code setDropFirst} is never called: the default value of {@code SpringLiquibase}
 * is {@code false}, and {@code LiquibaseNeverDropsFirstTest} refuses, across the whole repository, any
 * call that would arm it.</p>
 */
@Slf4j
public class GraalMigrations implements InitializingBean, ResourceLoaderAware {

    /**
     * A migration: the targeted schema, and the master changelog that populates it.
     *
     * <p>Two entries share {@code s_system} ({@code job} and {@code secret}): this is the
     * legacy split, kept — two storage modules, a single schema.</p>
     */
    public record Migration(String schema, String changeLog) {
    }

    /**
     * The order is deterministic and deliberate: tenants first, then identities, then the
     * rest. No changelog depends on another today, but a stable order makes two
     * startups comparable.
     */
    public static final List<Migration> MIGRATIONS = List.of(
            new Migration("s_tenant", "classpath:/db/changelog/db.changelog-tenant-master.xml"),
            new Migration("s_iam", "classpath:/db/changelog/db.changelog-iam-master.xml"),
            new Migration("s_system", "classpath:/db/changelog/db.changelog-job-master.xml"),
            new Migration("s_system", "classpath:/db/changelog/db.changelog-secret-master.xml"),
            new Migration("s_billing", "classpath:/db/changelog/db.changelog-billing-master.xml"),
            new Migration("s_meta", "classpath:/db/changelog/db.changelog-meta-master.xml"),
            new Migration("s_notification", "classpath:/db/changelog/db.changelog-notification-master.xml"),
            new Migration("s_support", "classpath:/db/changelog/db.changelog-support-master.xml"),
            new Migration("s_firewall", "classpath:/db/changelog/db.changelog-firewall-master.xml"),
            // ADR 0080 (2026-10-10): the ai context — LLM gateway, RAG, agent governance.
            new Migration("s_ai", "classpath:/db/changelog/db.changelog-ai-master.xml"));

    /**
     * The table of the fingerprints of COMPLETE migrations (startup workstream, 2026-11-03). Outside
     * Liquibase, like the schemas and like {@code DATABASECHANGELOG}: it is the bookkeeping of the
     * migration launcher, read BEFORE any changelog.
     */
    public static final String FINGERPRINT_TABLE = "s_system.migration_fingerprint";

    /** What Liquibase reads: every changelog, CSV and SQL under this folder (verified on 2026-11-03). */
    static final String CHANGELOG_RESOURCES = "classpath*:db/changelog/**/*";
    private static final String CHANGELOG_ROOT = "db/changelog/";

    private final DataSource dataSource;
    private final String contexts;
    private final Map<String, String> changeLogParameters;
    private final boolean skipWhenUnchanged;
    private final List<Migration> migrations;
    private ResourceLoader resourceLoader;
    private boolean skipped;

    /** Always runs the changelogs (behavior before 2026-11-03; it is that of the tests). */
    public GraalMigrations(DataSource dataSource, String contexts, Map<String, String> changeLogParameters) {
        this(dataSource, contexts, changeLogParameters, false);
    }

    /**
     * @param skipWhenUnchanged true: does not launch Liquibase if THIS database has already run to completion
     *                          EXACTLY these changelogs, with these contexts and this version of
     *                          Liquibase — see {@link #fingerprint()}. No effect outside PostgreSQL and
     *                          as soon as a changelog parameter is set.
     */
    public GraalMigrations(DataSource dataSource, String contexts, Map<String, String> changeLogParameters,
                           boolean skipWhenUnchanged) {
        this(dataSource, contexts, changeLogParameters, skipWhenUnchanged, List.of());
    }

    /**
     * @param contributed the migrations of the add-on modules (ADR 0130), already checked: each one in a schema that is
     *                    not of the platform. They run after {@link #MIGRATIONS}, under the same lock, and count in
     *                    the fingerprint: installing, upgrading or removing a module makes Liquibase run again.
     */
    public GraalMigrations(DataSource dataSource, String contexts, Map<String, String> changeLogParameters,
                           boolean skipWhenUnchanged, List<Migration> contributed) {
        this.dataSource = dataSource;
        this.contexts = contexts;
        this.changeLogParameters = changeLogParameters == null ? Map.of() : Map.copyOf(changeLogParameters);
        this.skipWhenUnchanged = skipWhenUnchanged;
        List<Migration> all = new ArrayList<>(MIGRATIONS);
        all.addAll(contributed);
        this.migrations = List.copyOf(all);
    }

    /** True if the last {@link #afterPropertiesSet()} launched no changelog (known fingerprint). */
    public boolean skipped() {
        return this.skipped;
    }

    @Override
    public void setResourceLoader(ResourceLoader resourceLoader) {
        this.resourceLoader = resourceLoader;
    }

    /** The distinct schemas targeted by {@link #MIGRATIONS}, in order of first appearance: those of the platform. */
    public static Set<String> schemas() {
        return schemas(MIGRATIONS);
    }

    private static Set<String> schemas(List<Migration> migrations) {
        return new LinkedHashSet<>(migrations.stream().map(Migration::schema).toList());
    }

    /**
     * The key of the advisory lock that serializes migrations between replicas (audit R3.6):
     * "graal" in ASCII, then {@code 0x4D} ("M").
     */
    public static final long MIGRATION_LOCK = 0x677261616C00004DL;

    /**
     * <h2>Two replicas starting together (audit R3.6)</h2>
     * <p>The pom pulls {@code liquibase-nochangeloglock}: Liquibase takes NO
     * {@code DATABASECHANGELOGLOCK} lock. With one replica, no effect. With two (two new pods
     * starting together), two processes would run the same changesets at the same time — and even
     * {@code CREATE SCHEMA IF NOT EXISTS} is not safe under concurrency (violation of
     * {@code pg_namespace_nspname_index}). So we hold, during ALL the migrations, a session
     * advisory lock ({@code pg_advisory_lock}) on a separate connection: the second
     * replica waits for the first to finish, then finds nothing left to run. The lock drops with
     * the connection, even if the process dies halfway.</p>
     */
    @Override
    public void afterPropertiesSet() throws Exception {
        try (Connection lock = this.dataSource.getConnection()) {
            boolean postgres = isPostgres(lock);
            if (postgres) {
                log.info("Liquibase: waiting for the migration lock ({})", Long.toHexString(MIGRATION_LOCK));
                try (Statement statement = lock.createStatement()) {
                    statement.execute("select pg_advisory_lock(" + MIGRATION_LOCK + ")");
                }
            }
            try {
                createSchemas();
                String fingerprint = postgres && fingerprintApplies() ? fingerprint() : null;
                if (fingerprint != null && alreadyApplied(lock, fingerprint)) {
                    this.skipped = true;
                    log.info("Liquibase: fingerprint {} already played to the end on this database: no changelog run "
                            + "(graal.liquibase.skip-when-unchanged=false to replay everything)", fingerprint.substring(0, 12));
                    return;
                }
                this.skipped = false;
                for (Migration migration : this.migrations) {
                    run(migration);
                }
                if (fingerprint != null) {
                    record(lock, fingerprint);
                }
            } finally {
                if (postgres) {
                    try (Statement statement = lock.createStatement()) {
                        statement.execute("select pg_advisory_unlock(" + MIGRATION_LOCK + ")");
                    }
                }
            }
        }
        log.info("Liquibase: {} changelogs played on {} schemas, contexts [{}]",
                this.migrations.size(), schemas(this.migrations).size(), this.contexts);
    }

    /**
     * <h2>Why skip Liquibase (startup workstream, 2026-11-03)</h2>
     * <p>At each startup, the 10 changelogs were re-read, parsed and compared with their
     * {@code DATABASECHANGELOG} to run NOTHING: 3.3 s on 4 CPUs, 4.9 s on the pod's 2 CPUs
     * (chart limit), that is a quarter of the startup. The common case — a pod that restarts, a
     * second replica, a rollout without a changeset — pays this price for nothing.</p>
     *
     * <h2>What is compared</h2>
     * <p>A SHA-256 fingerprint of everything that decides what Liquibase would run: the content and
     * relative path of each resource under {@code db/changelog/} (XML, CSV, SQL), the
     * {@link #MIGRATIONS} list (schema, master changelog) followed by that of the add-on modules, the
     * contexts and the Liquibase version.
     * It is only recorded in {@link #FINGERPRINT_TABLE} AFTER the ten changelogs have been
     * run without error, under the advisory lock: when present, it says "this database has already run
     * exactly this to completion". Any change to a changelog, a seed CSV, the
     * contexts or Liquibase changes the fingerprint, and Liquibase runs as before (including its
     * checksum validation).</p>
     *
     * <h2>What is not covered, and what to do</h2>
     * <ul>
     *   <li>a database modified BY HAND behind Liquibase's back (row of {@code DATABASECHANGELOG}
     *       erased, table dropped): Liquibase would only repair it by replaying. What to do:
     *       {@code GRAAL_LIQUIBASE_SKIP_WHEN_UNCHANGED=false} for one startup, or
     *       {@code delete from s_system.migration_fingerprint};</li>
     *   <li>changelog parameters set ({@code graal.liquibase.parameters.*}): never a
     *       skip, because the fingerprint would have to carry their values — secrets — and nothing
     *       derived from them is written to the database;</li>
     *   <li>a database that is not PostgreSQL: never a skip.</li>
     * </ul>
     * <p>An OLDER version that restarts after a more recent one (rollout, rollback)
     * has its own fingerprint: already recorded, it skips; otherwise Liquibase finds nothing to run
     * (additive changelogs) and records it. The fingerprints accumulate, one row per version.</p>
     */
    private boolean fingerprintApplies() {
        return this.skipWhenUnchanged && this.changeLogParameters.isEmpty();
    }

    /** The fingerprint described by {@link #fingerprintApplies()}, in hexadecimal. */
    String fingerprint() throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
        update(digest, "graal-migrations-v1");
        update(digest, "liquibase=" + liquibase.util.LiquibaseUtil.getBuildVersion());
        update(digest, "contexts=" + this.contexts);
        for (Migration migration : this.migrations) {
            update(digest, "migration=" + migration.schema() + "=" + migration.changeLog());
        }
        List<Resource> resources = new ArrayList<>();
        for (Resource resource : ResourcePatternUtils.getResourcePatternResolver(this.resourceLoader)
                .getResources(CHANGELOG_RESOURCES)) {
            if (resource.isReadable() && relativePath(resource) != null) {
                resources.add(resource);
            }
        }
        if (resources.isEmpty()) {
            throw new IllegalStateException("no changelog under " + CHANGELOG_RESOURCES + ": fingerprint impossible");
        }
        // A jar built without directory entries hides its files from this pattern: the changelog of the module would run
        // once and its changes never would. Better no startup than tables one version behind.
        for (Migration migration : this.migrations) {
            String path = migration.changeLog().replaceFirst("^classpath:/*", "");
            boolean seen = false;
            for (Resource resource : resources) {
                seen = seen || path.equals(relativePath(resource));
            }
            if (!seen) {
                throw new IllegalStateException("changelog " + path + " not found under " + CHANGELOG_RESOURCES
                        + ": is it in a jar without directory entries?");
            }
        }
        List<String[]> entries = new ArrayList<>();
        for (Resource resource : resources) {
            byte[] content;
            try (InputStream in = resource.getInputStream()) {
                content = in.readAllBytes();
            }
            entries.add(new String[]{relativePath(resource), HexFormat.of().formatHex(sha256(content))});
        }
        // The relative path, never the URL: the same image must give the same fingerprint wherever it
        // is unpacked. A same path present twice (test classpath) is told apart by its content.
        entries.sort(Comparator.<String[], String>comparing(e -> e[0]).thenComparing(e -> e[1]));
        for (String[] entry : entries) {
            update(digest, "resource=" + entry[0] + "=" + entry[1]);
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static String relativePath(Resource resource) throws IOException {
        String url = resource.getURL().toString();
        int at = url.lastIndexOf(CHANGELOG_ROOT);
        if (at < 0 || url.endsWith("/")) {
            return null;
        }
        return url.substring(at);
    }

    private static byte[] sha256(byte[] content) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(content);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void update(MessageDigest digest, String line) {
        digest.update(line.getBytes(StandardCharsets.UTF_8));
        digest.update((byte) '\n');
    }

    private static void ensureFingerprintTable(Connection connection) throws java.sql.SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE IF NOT EXISTS " + FINGERPRINT_TABLE + " ("
                    + "fingerprint varchar(64) PRIMARY KEY, "
                    + "contexts text NOT NULL, "
                    + "liquibase_version varchar(64) NOT NULL, "
                    + "applied_at timestamptz NOT NULL)");
        }
    }

    private static boolean alreadyApplied(Connection connection, String fingerprint) throws java.sql.SQLException {
        ensureFingerprintTable(connection);
        try (PreparedStatement statement = connection.prepareStatement(
                "select 1 from " + FINGERPRINT_TABLE + " where fingerprint = ?")) {
            statement.setString(1, fingerprint);
            try (ResultSet rs = statement.executeQuery()) {
                return rs.next();
            }
        }
    }

    private void record(Connection connection, String fingerprint) throws java.sql.SQLException {
        ensureFingerprintTable(connection);
        try (PreparedStatement statement = connection.prepareStatement(
                "insert into " + FINGERPRINT_TABLE + " (fingerprint, contexts, liquibase_version, applied_at) "
                        + "values (?, ?, ?, ?) on conflict (fingerprint) do nothing")) {
            statement.setString(1, fingerprint);
            statement.setString(2, String.valueOf(this.contexts));
            statement.setString(3, liquibase.util.LiquibaseUtil.getBuildVersion());
            statement.setObject(4, OffsetDateTime.now(ZoneOffset.UTC));
            statement.executeUpdate();
        }
        log.info("Liquibase: fingerprint {} recorded ({})", fingerprint.substring(0, 12), FINGERPRINT_TABLE);
    }

    static boolean isPostgres(Connection connection) throws java.sql.SQLException {
        return "PostgreSQL".equalsIgnoreCase(connection.getMetaData().getDatabaseProductName());
    }

    private void createSchemas() throws Exception {
        try (Connection connection = this.dataSource.getConnection();
             Statement statement = connection.createStatement()) {
            for (String schema : schemas(this.migrations)) {
                // The name comes from a code constant (of the platform, or of a module whose schema name
                // ModuleRegistry has checked), never from an input: no concatenation from an external source here.
                statement.execute("CREATE SCHEMA IF NOT EXISTS " + schema);
                log.debug("Schema {} present", schema);
            }
        }
    }

    private void run(Migration migration) throws Exception {
        log.info("Liquibase: {} -> {}", migration.changeLog(), migration.schema());
        SpringLiquibase liquibase = new SpringLiquibase();
        liquibase.setResourceLoader(this.resourceLoader);
        liquibase.setDataSource(this.dataSource);
        liquibase.setChangeLog(migration.changeLog());
        liquibase.setDefaultSchema(migration.schema());
        liquibase.setLiquibaseSchema(migration.schema());
        liquibase.setContexts(this.contexts);
        liquibase.setShouldRun(true);
        // The changelog parameters: that is how, and the only way, Liquibase substitutes
        // a ${...}. It does NOT read the environment (backend/ENV.md §4.1). The `graal` context
        // needs none — its CSVs carry none — but the legacy contexts do.
        if (!this.changeLogParameters.isEmpty()) {
            liquibase.setChangeLogParameters(new LinkedHashMap<>(this.changeLogParameters));
        }
        liquibase.afterPropertiesSet();
    }
}
