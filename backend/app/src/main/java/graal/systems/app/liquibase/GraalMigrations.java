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
 * Joue les migrations Liquibase, <strong>un changelog par schema</strong>, au demarrage.
 *
 * <h2>Pourquoi cette classe existe</h2>
 * <p>Mesure faite en montant la plateforme sur k3d : apres le demarrage de {@code graal-api}, la
 * base {@code graal} contenait <strong>0 schema {@code s_*} et 0 table applicative</strong>. Aucun
 * appel API authentifie ne pouvait donc aboutir — pas de table {@code tenant}, pas de resolution
 * d'emetteur, pas de RBAC. Trois causes cumulees :</p>
 * <ol>
 *   <li>{@code spring.liquibase.enabled: false} : l'auto-configuration de Boot est coupee ;</li>
 *   <li>{@code ProtectedLiquibaseConfiguration} est sous
 *       {@code @ConditionalOnProperty("spring.liquibase.ensure.enabled")}, propriete que
 *       <strong>rien ne pose</strong> ;</li>
 *   <li>et meme activee, elle n'aurait eu <strong>aucune DataSource JDBC</strong> : le monolithe
 *       n'a qu'une connexion R2DBC, et Liquibase est du JDBC.</li>
 * </ol>
 *
 * <h2>Pourquoi ce n'est pas l'auto-configuration de Boot</h2>
 * <p>{@code LiquibaseAutoConfiguration} construit <strong>un</strong> {@code SpringLiquibase}, donc
 * un seul changelog et un seul schema. graal en a <strong>neuf</strong>, un par service, avec
 * {@code default-schema} et {@code liquibase-schema} differents — c'est le « schema par service »
 * que le plan conserve explicitement. {@code spring.liquibase.enabled} reste donc a {@code false}
 * <em>a dessein</em> : ce n'est pas « les migrations sont coupees », c'est « ce n'est pas Boot qui
 * les joue ».</p>
 *
 * <h2>Les schemas</h2>
 * <p>Liquibase ecrit sa table {@code DATABASECHANGELOG} dans {@code liquibaseSchema} : ce schema
 * doit exister <strong>avant</strong>. Un seul changelog du legacy porte un
 * {@code CREATE SCHEMA} (firewall), et il est sous contexte {@code local}. En local
 * {@code dev/postgres/init/} les cree ; sur un cluster, avec une base fournie par l'operateur
 * Zalando, <strong>personne</strong> ne les cree. On les pose donc ici, en
 * {@code CREATE SCHEMA IF NOT EXISTS}, idempotent, avant toute migration.</p>
 *
 * <h2>Jamais de purge</h2>
 * <p>{@code setDropFirst} n'est jamais appele : la valeur par defaut de {@code SpringLiquibase}
 * est {@code false}, et {@code LiquibaseNeverDropsFirstTest} refuse dans tout le depot le moindre
 * appel qui l'armerait.</p>
 */
@Slf4j
public class GraalMigrations implements InitializingBean, ResourceLoaderAware {

    /**
     * Une migration : le schema vise, et le changelog maitre qui le peuple.
     *
     * <p>Deux entrees partagent {@code s_system} ({@code job} et {@code secret}) : c'est le
     * decoupage du legacy, conserve — deux modules de stockage, un seul schema.</p>
     */
    public record Migration(String schema, String changeLog) {
    }

    /**
     * L'ordre est deterministe et volontaire : les locataires d'abord, puis les identites, puis le
     * reste. Aucun changelog ne depend aujourd'hui d'un autre, mais un ordre stable rend deux
     * demarrages comparables.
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
            // ADR 0080 (2026-10-10) : le contexte ai — passerelle LLM, RAG, gouvernance des agents.
            new Migration("s_ai", "classpath:/db/changelog/db.changelog-ai-master.xml"));

    /**
     * La table des empreintes de migrations COMPLÈTES (chantier démarrage, 2026-11-03). Hors
     * Liquibase, comme les schémas et comme {@code DATABASECHANGELOG} : c'est la comptabilité du
     * lanceur de migrations, lue AVANT tout changelog.
     */
    public static final String FINGERPRINT_TABLE = "s_system.migration_fingerprint";

    /** Ce que lit Liquibase : tout changelog, CSV et SQL sous ce dossier (vérifié le 2026-11-03). */
    static final String CHANGELOG_RESOURCES = "classpath*:db/changelog/**/*";
    private static final String CHANGELOG_ROOT = "db/changelog/";

    private final DataSource dataSource;
    private final String contexts;
    private final Map<String, String> changeLogParameters;
    private final boolean skipWhenUnchanged;
    private ResourceLoader resourceLoader;
    private boolean skipped;

    /** Joue toujours les changelogs (comportement d'avant le 2026-11-03 ; c'est celui des tests). */
    public GraalMigrations(DataSource dataSource, String contexts, Map<String, String> changeLogParameters) {
        this(dataSource, contexts, changeLogParameters, false);
    }

    /**
     * @param skipWhenUnchanged vrai : ne lance pas Liquibase si CETTE base a déjà joué jusqu'au bout
     *                          EXACTEMENT ces changelogs, avec ces contextes et cette version de
     *                          Liquibase — voir {@link #fingerprint()}. Sans effet hors PostgreSQL et
     *                          dès qu'un paramètre de changelog est posé.
     */
    public GraalMigrations(DataSource dataSource, String contexts, Map<String, String> changeLogParameters,
                           boolean skipWhenUnchanged) {
        this.dataSource = dataSource;
        this.contexts = contexts;
        this.changeLogParameters = changeLogParameters == null ? Map.of() : Map.copyOf(changeLogParameters);
        this.skipWhenUnchanged = skipWhenUnchanged;
    }

    /** Vrai si le dernier {@link #afterPropertiesSet()} n'a lancé aucun changelog (empreinte connue). */
    public boolean skipped() {
        return this.skipped;
    }

    @Override
    public void setResourceLoader(ResourceLoader resourceLoader) {
        this.resourceLoader = resourceLoader;
    }

    /** Les schemas distincts visés par {@link #MIGRATIONS}, dans l'ordre de première apparition. */
    public static Set<String> schemas() {
        return new LinkedHashSet<>(MIGRATIONS.stream().map(Migration::schema).toList());
    }

    /**
     * La cle du verrou consultatif qui serialise les migrations entre repliques (audit R3.6) :
     * « graal » en ASCII, puis {@code 0x4D} (« M »).
     */
    public static final long MIGRATION_LOCK = 0x677261616C00004DL;

    /**
     * <h2>Deux repliques qui demarrent ensemble (audit R3.6)</h2>
     * <p>Le pom tire {@code liquibase-nochangeloglock} : Liquibase ne pose AUCUN verrou
     * {@code DATABASECHANGELOGLOCK}. A une replique, sans effet. A deux (deux pods neufs qui
     * demarrent ensemble), deux processus joueraient les memes changesets en meme temps — et meme
     * {@code CREATE SCHEMA IF NOT EXISTS} n'est pas sur en concurrence (violation de
     * {@code pg_namespace_nspname_index}). On tient donc, pendant TOUTES les migrations, un verrou
     * consultatif de session ({@code pg_advisory_lock}) sur une connexion a part : la seconde
     * replique attend la fin de la premiere, puis ne trouve plus rien a jouer. Le verrou tombe avec
     * la connexion, meme si le processus meurt au milieu.</p>
     */
    @Override
    public void afterPropertiesSet() throws Exception {
        try (Connection lock = this.dataSource.getConnection()) {
            boolean postgres = isPostgres(lock);
            if (postgres) {
                log.info("Liquibase: attente du verrou des migrations ({})", Long.toHexString(MIGRATION_LOCK));
                try (Statement statement = lock.createStatement()) {
                    statement.execute("select pg_advisory_lock(" + MIGRATION_LOCK + ")");
                }
            }
            try {
                createSchemas();
                String fingerprint = postgres && fingerprintApplies() ? fingerprint() : null;
                if (fingerprint != null && alreadyApplied(lock, fingerprint)) {
                    this.skipped = true;
                    log.info("Liquibase: empreinte {} déjà jouée jusqu'au bout sur cette base : aucun changelog lancé "
                            + "(graal.liquibase.skip-when-unchanged=false pour tout rejouer)", fingerprint.substring(0, 12));
                    return;
                }
                this.skipped = false;
                for (Migration migration : MIGRATIONS) {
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
                MIGRATIONS.size(), schemas().size(), this.contexts);
    }

    /**
     * <h2>Pourquoi sauter Liquibase (chantier démarrage, 2026-11-03)</h2>
     * <p>À chaque démarrage, les 10 changelogs étaient relus, analysés et comparés à leur
     * {@code DATABASECHANGELOG} pour ne RIEN jouer : 3,3 s sur 4 CPU, 4,9 s sur les 2 CPU du pod
     * (limite du chart), soit le quart du démarrage. Le cas courant — un pod qui redémarre, une
     * seconde réplique, un rollout sans changeset — paie ce prix pour rien.</p>
     *
     * <h2>Ce qui est comparé</h2>
     * <p>Une empreinte SHA-256 de tout ce qui décide de ce que Liquibase jouerait : le contenu et le
     * chemin relatif de chaque ressource sous {@code db/changelog/} (XML, CSV, SQL), la liste
     * {@link #MIGRATIONS} (schéma, changelog maître), les contextes et la version de Liquibase.
     * Elle n'est inscrite dans {@link #FINGERPRINT_TABLE} qu'APRÈS que les dix changelogs ont été
     * joués sans erreur, sous le verrou consultatif : présente, elle dit « cette base a déjà joué
     * exactement ceci jusqu'au bout ». Toute modification d'un changelog, d'un CSV de seed, des
     * contextes ou de Liquibase change l'empreinte, et Liquibase tourne comme avant (sa validation
     * des sommes de contrôle comprise).</p>
     *
     * <h2>Ce qui n'est pas couvert, et le geste</h2>
     * <ul>
     *   <li>une base modifiée À LA MAIN derrière Liquibase (ligne de {@code DATABASECHANGELOG}
     *       effacée, table supprimée) : Liquibase ne la réparerait qu'en rejouant. Le geste :
     *       {@code GRAAL_LIQUIBASE_SKIP_WHEN_UNCHANGED=false} le temps d'un démarrage, ou
     *       {@code delete from s_system.migration_fingerprint} ;</li>
     *   <li>des paramètres de changelog posés ({@code graal.liquibase.parameters.*}) : jamais de
     *       saut, parce que l'empreinte devrait porter leurs valeurs — des secrets — et qu'on n'en
     *       écrit aucun dérivé en base ;</li>
     *   <li>une base qui n'est pas PostgreSQL : jamais de saut.</li>
     * </ul>
     * <p>Une version plus ANCIENNE qui redémarre après une plus récente (rollout, retour arrière)
     * a son empreinte à elle : déjà inscrite, elle saute ; sinon Liquibase ne trouve rien à jouer
     * (changelogs additifs) et l'inscrit. Les empreintes s'accumulent, une ligne par version.</p>
     */
    private boolean fingerprintApplies() {
        return this.skipWhenUnchanged && this.changeLogParameters.isEmpty();
    }

    /** L'empreinte décrite par {@link #fingerprintApplies()}, en hexadécimal. */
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
        for (Migration migration : MIGRATIONS) {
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
            throw new IllegalStateException("aucun changelog sous " + CHANGELOG_RESOURCES + " : empreinte impossible");
        }
        List<String[]> entries = new ArrayList<>();
        for (Resource resource : resources) {
            byte[] content;
            try (InputStream in = resource.getInputStream()) {
                content = in.readAllBytes();
            }
            entries.add(new String[]{relativePath(resource), HexFormat.of().formatHex(sha256(content))});
        }
        // Le chemin relatif, jamais l'URL : la même image doit donner la même empreinte où qu'elle
        // soit dépliée. Un même chemin présent deux fois (classpath de test) est départagé par son contenu.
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
        log.info("Liquibase: empreinte {} inscrite ({})", fingerprint.substring(0, 12), FINGERPRINT_TABLE);
    }

    static boolean isPostgres(Connection connection) throws java.sql.SQLException {
        return "PostgreSQL".equalsIgnoreCase(connection.getMetaData().getDatabaseProductName());
    }

    private void createSchemas() throws Exception {
        try (Connection connection = this.dataSource.getConnection();
             Statement statement = connection.createStatement()) {
            for (String schema : schemas()) {
                // Le nom vient d'une constante du code, jamais d'une entree : pas de concatenation
                // depuis une source externe ici.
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
        // Les parametres de changelog : c'est par la, et seulement par la, que Liquibase substitue
        // un ${...}. Il ne lit PAS l'environnement (backend/ENV.md §4.1). Le contexte `graal` n'en
        // a besoin d'aucun — ses CSV n'en portent aucun — mais les contextes du legacy, si.
        if (!this.changeLogParameters.isEmpty()) {
            liquibase.setChangeLogParameters(new LinkedHashMap<>(this.changeLogParameters));
        }
        liquibase.afterPropertiesSet();
    }
}
