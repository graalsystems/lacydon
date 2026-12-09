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
 * Les migrations sont câblées, et elles le restent.
 *
 * <p>Le défaut trouvé en montant la plateforme sur k3d n'était pas un changelog cassé : c'était
 * qu'<strong>aucun</strong> ne tournait. Base {@code graal} après démarrage : 0 schéma {@code s_*},
 * 0 table. Ce test empêche les deux façons de le reproduire — oublier de câbler un module de
 * stockage, et se tromper de schéma.</p>
 */
class GraalMigrationsTest {

    private static final Path ROOT = Path.of(System.getProperty("rootroot.basedir", ".."));
    private static final Pattern DEFAULT_SCHEMA = Pattern.compile("default-schema:\\s*(\\S+)");
    private static final Pattern CHANGE_LOG = Pattern.compile("change-log:\\s*classpath:(\\S+)");

    @Test
    @DisplayName("chaque changelog maître du dépôt est joué, et aucun n'est inventé")
    void everyMasterChangelogIsWired() throws IOException {
        // Tout changelog maitre des sources principales, QUEL QUE SOIT son module : aujourd'hui
        // dans les modules jdbc-*, dans app apres la fusion des poms (C8). Filtrer sur un chemin de
        // module (« /extensions/jdbc- », avant C7) aurait vide cette liste a la fusion.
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

        assertThat(onDisk).as("changelogs maîtres des modules de stockage").hasSizeGreaterThanOrEqualTo(9);
        assertThat(wired).as("un module de stockage n'est pas câblé, ou l'est en trop")
                .containsExactlyElementsOf(onDisk);
    }

    @Test
    @DisplayName("chaque changelog vise le schéma que son module déclare")
    void everyChangelogTargetsItsOwnSchema() throws IOException {
        Map<String, String> declared = new TreeMap<>();
        // Toute configuration de test qui declare un schema et un changelog, quel que soit son
        // module et son nom : application.yml des modules jdbc-* aujourd'hui,
        // application-<contexte>-test.yml dans app apres la fusion (C8).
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

        // Non-vacuité : si les yml de test disparaissaient, ce test ne prouverait plus rien.
        assertThat(declared).as("modules de stockage qui déclarent leur schéma").hasSizeGreaterThanOrEqualTo(8);

        List<String> mismatches = new ArrayList<>();
        for (GraalMigrations.Migration migration : GraalMigrations.MIGRATIONS) {
            String path = migration.changeLog().substring("classpath:".length());
            String expected = declared.get(path);
            if (expected != null && !expected.equals(migration.schema())) {
                mismatches.add(path + " : câblé sur " + migration.schema() + ", déclaré " + expected);
            }
        }
        assertThat(mismatches).isEmpty();
    }

    @Test
    @DisplayName("chaque changelog câblé existe vraiment sur le classpath de l'application")
    void everyWiredChangelogIsOnTheClasspath() {
        List<String> missing = GraalMigrations.MIGRATIONS.stream()
                .map(m -> m.changeLog().substring("classpath:".length()))
                .filter(path -> GraalMigrationsTest.class.getResource(path) == null)
                .toList();

        assertThat(missing).as("changelogs câblés mais absents du jar").isEmpty();
    }

    @Test
    @DisplayName("les schémas créés au démarrage sont exactement ceux que les changelogs visent")
    void theCreatedSchemasCoverEveryChangelog() {
        assertThat(GraalMigrations.schemas())
                .containsExactly("s_tenant", "s_iam", "s_system", "s_billing", "s_meta",
                        "s_notification", "s_support", "s_firewall", "s_ai");
    }

    // --- la traduction d'URL, et le piège de la casse de sslMode --------------------------------

    @Test
    @DisplayName("r2dbc -> jdbc, et sslMode devient sslmode (pgjdbc ne lit que la minuscule)")
    void theR2dbcUrlIsTranslated() {
        assertThat(LiquibaseModule.toJdbc("r2dbc:postgresql://db:5432/graal"))
                .isEqualTo("jdbc:postgresql://db:5432/graal");
        assertThat(LiquibaseModule.toJdbc("r2dbc:postgresql://db:5432/graal?sslMode=require"))
                .isEqualTo("jdbc:postgresql://db:5432/graal?sslmode=require");
        // Une base Zalando refuse toute connexion en clair : se tromper de casse ici, c'est un
        // « pg_hba.conf rejects connection … no encryption » au démarrage.
        assertThat(LiquibaseModule.toJdbc("r2dbc:postgresql://db:5432/graal?sslMode=prefer&connectTimeout=5s"))
                .contains("sslmode=prefer")
                .doesNotContain("sslMode=");
    }

    @Test
    @DisplayName("un pool r2dbc et une URL déjà JDBC passent sans dégât")
    void otherUrlShapesSurvive() {
        assertThat(LiquibaseModule.toJdbc("r2dbc:pool:postgresql://db:5432/graal"))
                .isEqualTo("jdbc:postgresql://db:5432/graal");
        assertThat(LiquibaseModule.toJdbc("jdbc:postgresql://db:5432/graal"))
                .isEqualTo("jdbc:postgresql://db:5432/graal");
        assertThat(LiquibaseModule.toJdbc("")).isEmpty();
        assertThat(LiquibaseModule.toJdbc(null)).isEmpty();
    }

    @Test
    @DisplayName("l'URL journalisée ne porte jamais de mot de passe")
    void theLoggedUrlIsRedacted() {
        assertThat(LiquibaseModule.redact("jdbc:postgresql://db:5432/graal?user=graal&password=s3cr3t"))
                .doesNotContain("s3cr3t")
                .contains("password=***");
        assertThat(LiquibaseModule.redact("jdbc:postgresql://graal:s3cr3t@db:5432/graal"))
                .doesNotContain("s3cr3t");
    }
}
