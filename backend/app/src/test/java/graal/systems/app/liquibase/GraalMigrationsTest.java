package graal.systems.app.liquibase;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The migrations are wired, and they stay so.
 *
 * <p>The defect found while bringing up the platform on k3d was not a broken changelog: it was
 * that <strong>none</strong> was running. Database {@code graal} after startup: 0 {@code s_*} schema,
 * 0 table. This test prevents the two ways of reproducing it — forgetting to wire a storage
 * module, and getting the schema wrong.</p>
 */
class GraalMigrationsTest {

    private static final Path ROOT = Path.of(System.getProperty("rootroot.basedir", ".."));
    private static final Pattern DEFAULT_SCHEMA = Pattern.compile("default-schema:\\s*(\\S+)");
    private static final Pattern CHANGE_LOG = Pattern.compile("change-log:\\s*classpath:(\\S+)");

    @Test
    @DisplayName("every master changelog of the repository is played, and none is made up")
    void everyMasterChangelogIsWired() throws IOException {
        // Every master changelog of the main sources, WHATEVER its module: today
        // in the jdbc-* modules, in app after the merge of the poms (C8). Filtering on a module
        // path ("/extensions/jdbc-", before C7) would have emptied this list at the merge.
        List<String> onDisk;
        try (Stream<Path> walk = Files.walk(ROOT)) {
            onDisk = walk.filter(Files::isRegularFile)
                    .filter(p -> !p.toString().contains("/target/"))
                    .filter(p -> p.toString().replace('\\', '/').contains("/src/main/resources/db/changelog/"))
                    .map(p -> p.getFileName().toString())
                    .filter(name -> name.endsWith("-master.xml"))
                    .sorted()
                    .toList();
        }

        List<String> wired = GraalMigrations.MIGRATIONS.stream()
                .map(m -> m.changeLog().substring(m.changeLog().lastIndexOf('/') + 1))
                .sorted()
                .toList();

        assertThat(onDisk).as("master changelogs of the storage modules").hasSizeGreaterThanOrEqualTo(9);
        assertThat(wired).as("a storage module is not wired, or one too many is")
                .containsExactlyElementsOf(onDisk);
    }

    @Test
    @DisplayName("each changelog targets the schema that its module declares")
    void everyChangelogTargetsItsOwnSchema() throws IOException {
        Map<String, String> declared = new TreeMap<>();
        // Every test configuration that declares a schema and a changelog, whatever its
        // module and its name: application.yml of the jdbc-* modules today,
        // application-<context>-test.yml in app after the merge (C8).
        try (Stream<Path> walk = Files.walk(ROOT)) {
            for (Path file : walk.filter(Files::isRegularFile)
                    .filter(p -> !p.toString().contains("/target/"))
                    .filter(p -> p.toString().replace('\\', '/').contains("/src/test/resources/"))
                    .filter(p -> p.getFileName().toString().endsWith(".yml"))
                    .toList()) {
                String content = Files.readString(file, StandardCharsets.UTF_8);
                Matcher schema = DEFAULT_SCHEMA.matcher(content);
                Matcher changeLog = CHANGE_LOG.matcher(content);
                if (schema.find() && changeLog.find()) {
                    declared.put(changeLog.group(1), schema.group(1));
                }
            }
        }

        // Non-vacuity: if the test ymls disappeared, this test would prove nothing anymore.
        assertThat(declared).as("storage modules that declare their schema").hasSizeGreaterThanOrEqualTo(8);

        List<String> mismatches = new ArrayList<>();
        for (GraalMigrations.Migration migration : GraalMigrations.MIGRATIONS) {
            String path = migration.changeLog().substring("classpath:".length());
            String expected = declared.get(path);
            if (expected != null && !expected.equals(migration.schema())) {
                mismatches.add(path + ": wired on " + migration.schema() + ", declared " + expected);
            }
        }
        assertThat(mismatches).isEmpty();
    }

    @Test
    @DisplayName("every wired changelog really exists on the application classpath")
    void everyWiredChangelogIsOnTheClasspath() {
        List<String> missing = GraalMigrations.MIGRATIONS.stream()
                .map(m -> m.changeLog().substring("classpath:".length()))
                .filter(path -> GraalMigrationsTest.class.getResource(path) == null)
                .toList();

        assertThat(missing).as("changelogs wired but missing from the jar").isEmpty();
    }

    @Test
    @DisplayName("the schemas created at startup are exactly those the changelogs target")
    void theCreatedSchemasCoverEveryChangelog() {
        assertThat(GraalMigrations.schemas())
                .containsExactly("s_tenant", "s_iam", "s_system", "s_billing", "s_meta",
                        "s_notification", "s_support", "s_firewall", "s_ai");
    }

    // --- the URL translation, and the sslMode case trap ----------------------------------------

    @Test
    @DisplayName("r2dbc -> jdbc, and sslMode becomes sslmode (pgjdbc only reads the lowercase one)")
    void theR2dbcUrlIsTranslated() {
        assertThat(LiquibaseModule.toJdbc("r2dbc:postgresql://db:5432/graal"))
                .isEqualTo("jdbc:postgresql://db:5432/graal");
        assertThat(LiquibaseModule.toJdbc("r2dbc:postgresql://db:5432/graal?sslMode=require"))
                .isEqualTo("jdbc:postgresql://db:5432/graal?sslmode=require");
        // A Zalando database refuses any plain-text connection: getting the case wrong here means a
        // "pg_hba.conf rejects connection … no encryption" at startup.
        assertThat(LiquibaseModule.toJdbc("r2dbc:postgresql://db:5432/graal?sslMode=prefer&connectTimeout=5s"))
                .contains("sslmode=prefer")
                .doesNotContain("sslMode=");
    }

    @Test
    @DisplayName("an r2dbc pool and an already JDBC URL pass through unharmed")
    void otherUrlShapesSurvive() {
        assertThat(LiquibaseModule.toJdbc("r2dbc:pool:postgresql://db:5432/graal"))
                .isEqualTo("jdbc:postgresql://db:5432/graal");
        assertThat(LiquibaseModule.toJdbc("jdbc:postgresql://db:5432/graal"))
                .isEqualTo("jdbc:postgresql://db:5432/graal");
        assertThat(LiquibaseModule.toJdbc("")).isEmpty();
        assertThat(LiquibaseModule.toJdbc(null)).isEmpty();
    }

    @Test
    @DisplayName("the logged URL never carries a password")
    void theLoggedUrlIsRedacted() {
        assertThat(LiquibaseModule.redact("jdbc:postgresql://db:5432/graal?user=graal&password=s3cr3t"))
                .doesNotContain("s3cr3t")
                .contains("password=***");
        assertThat(LiquibaseModule.redact("jdbc:postgresql://graal:s3cr3t@db:5432/graal"))
                .doesNotContain("s3cr3t");
    }
}
