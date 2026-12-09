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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Le contexte de seed <strong>{@code graal}</strong> — correctif obligatoire du plan
 * ({@code docs/plan-relance.md} §2 : « contexte de seed graal propre »).
 *
 * <h2>Pourquoi aucun contexte du legacy ne convenait</h2>
 * <ul>
 *   <li><strong>{@code prod} est casse</strong> : les changelogs referencent 47 CSV par contexte,
 *       {@code data/prod/} n'en contient que 17. 30 manquent (14 iam, 14 system, 2 billing), et un
 *       {@code loadUpdateData} sur un fichier absent fait echouer la migration. Mesure a jour au
 *       moment ou ce test a ete ecrit.</li>
 *   <li><strong>{@code local}, {@code dev}, {@code staging}, {@code beta} portent les locataires de
 *       demo du legacy</strong> (platform-demo-azure, platform-bka-internal…), des utilisateurs
 *       avec mot de passe, des secrets, et surtout des {@code ${S3_ACCESS_KEY_ID}} que Liquibase
 *       <strong>ne substitue pas</strong> : ce sont des parametres de changelog, pas
 *       l'environnement. La chaine litterale partirait en base (handoff J2, §2 point 7).</li>
 * </ul>
 *
 * <p>{@code graal} ne contient donc que des <strong>donnees de reference</strong> : les roles et
 * leurs permissions, les types d'instance, les versions de runtime, les quotas par defaut, et le
 * locataire plateforme {@code graal-admin}. Tout le reste est un fichier a en-tete seule — present,
 * pour que la migration passe, et vide, pour qu'elle n'invente rien.</p>
 */
class SeedGraalContextTest {

    private static final Path ROOT = Path.of(System.getProperty("rootroot.basedir", ".."));
    private static final String CONTEXT = "graal";

    private static final Pattern REFERENCE =
            Pattern.compile("file=\"db/changelog/data/\\$\\{context}/([^\"]+)\"");
    private static final Pattern DECLARATION =
            Pattern.compile("<property name=\"context\" value=\"graal\" context=\"graal\"/>");

    /** Ces tables DOIVENT rester vides : locataires de demo, secrets, ou donnees d'exploitation. */
    private static final Set<String> MUST_BE_EMPTY = Set.of(
            "init-data-user.csv", "init-data-secret.csv", "init-data-identity.csv",
            "init-data-identity_provider.csv", "init-data-role_assignment.csv",
            "init-data-bucket.csv", "init-data-job.csv", "init-data-run.csv",
            "init-data-runtime.csv", "init-data-style.csv", "init-data-price.csv",
            "init-data-subscription.csv", "init-data-firewall_rule.csv",
            "updates-0.1-data-bridge.csv", "updates-0.1-data-event.csv",
            "updates-0.1-data-project.csv", "updates-0.1-data-run.csv",
            "updates-0.2-data-dependency.csv", "updates-0.2-data-infrastructure.csv",
            "updates-0.2-data-job.csv", "updates-0.2-data-project.csv",
            "updates-0.2-data-quota_current.csv", "updates-0.2-data-runtime.csv",
            "updates-0.5-data-infrastructure.csv",
            "update-0.1-data-price.csv", "update-0.2-data-price.csv");

    /** Ces tables DOIVENT porter des lignes : sans elles, le RBAC et l'ordonnanceur n'ont rien. */
    private static final Set<String> MUST_HAVE_ROWS = Set.of(
            "init-data-role.csv", "init-data-permission.csv",
            "updates-0.5-data-instance_type.csv", "updates-0.2-data-runtime_version.csv",
            "init-data-tenant.csv");

    @Test
    @DisplayName("chaque CSV reference par un changelog existe dans le contexte graal")
    void everyReferencedFileExists() throws IOException {
        Map<Path, Set<String>> referenced = referencedFilesByMaster();
        // Les neuf changelogs maitres que l'application joue (GraalMigrations) sont tous retrouves
        // sur disque : si l'un disparait (module deplace, fusion des poms), ce test le dit au lieu
        // de verifier les huit autres en silence.
        assertThat(referenced).as("changelogs maitres joues par GraalMigrations").hasSize(GraalMigrations.MIGRATIONS.size());

        List<String> missing = new ArrayList<>();
        int total = 0;
        for (Map.Entry<Path, Set<String>> entry : referenced.entrySet()) {
            for (String name : entry.getValue()) {
                total++;
                Path file = resourcesRoot(entry.getKey()).resolve("db/changelog/data/" + CONTEXT).resolve(name);
                if (!Files.isRegularFile(file)) {
                    missing.add(ROOT.relativize(file).toString());
                }
            }
        }
        assertThat(missing).as("CSV manquants dans le contexte graal").isEmpty();
        assertThat(total).as("CSV references par contexte").isGreaterThanOrEqualTo(47);
    }

    @Test
    @DisplayName("le contexte graal est declare dans chaque changelog maitre")
    void theContextIsDeclared() throws IOException {
        List<String> undeclared = new ArrayList<>();
        List<Path> masters = masters();
        assertThat(masters).as("changelogs maitres joues par GraalMigrations").hasSize(GraalMigrations.MIGRATIONS.size());
        for (Path master : masters) {
            if (!DECLARATION.matcher(Files.readString(master, StandardCharsets.UTF_8)).find()) {
                undeclared.add(ROOT.relativize(master).toString());
            }
        }
        assertThat(undeclared).isEmpty();
    }

    @Test
    @DisplayName("aucun placeholder ${...} : Liquibase ne substitue pas l'environnement")
    void noPlaceholderSurvives() throws IOException {
        List<String> offenders = new ArrayList<>();
        List<Path> seeds = seedFiles();
        assertThat(seeds).as("CSV du contexte graal (le test ne doit pas tourner a vide)").hasSizeGreaterThanOrEqualTo(47);
        for (Path csv : seeds) {
            if (Files.readString(csv, StandardCharsets.UTF_8).contains("${")) {
                offenders.add(ROOT.relativize(csv).toString());
            }
        }
        assertThat(offenders).isEmpty();
    }

    @Test
    @DisplayName("les tables de demo et de secrets sont vides, les tables de reference ne le sont pas")
    void onlyReferenceDataIsSeeded() throws IOException {
        List<String> notEmpty = new ArrayList<>();
        List<String> empty = new ArrayList<>();
        int checkedEmpty = 0;
        int checkedRows = 0;

        for (Path csv : seedFiles()) {
            String name = csv.getFileName().toString();
            long rows = Files.readAllLines(csv, StandardCharsets.UTF_8).stream()
                    .filter(line -> !line.isBlank())
                    .count() - 1;
            if (MUST_BE_EMPTY.contains(name)) {
                checkedEmpty++;
                if (rows > 0) {
                    notEmpty.add(ROOT.relativize(csv) + " (" + rows + " lignes)");
                }
            } else if (MUST_HAVE_ROWS.contains(name)) {
                checkedRows++;
                if (rows <= 0) {
                    empty.add(ROOT.relativize(csv).toString());
                }
            }
        }

        assertThat(notEmpty).as("tables qui doivent rester vides").isEmpty();
        assertThat(empty).as("tables de reference vides").isEmpty();
        assertThat(checkedEmpty).isGreaterThanOrEqualTo(MUST_BE_EMPTY.size());
        assertThat(checkedRows).isGreaterThanOrEqualTo(MUST_HAVE_ROWS.size());
    }

    @Test
    @DisplayName("le seul locataire seede est graal-admin, et aucune ligne ne porte un locataire de demo")
    void onlyThePlatformTenantIsSeeded() throws IOException {
        // Retrouve par le changelog maitre du schema s_tenant, pas par un chemin de module Maven :
        // la fusion des poms (C8) deplacera le fichier, pas le changelog qui le reference.
        Path tenantMaster = master("s_tenant");
        Path tenants = resourcesRoot(tenantMaster).resolve("db/changelog/data/" + CONTEXT + "/init-data-tenant.csv");
        assertThat(tenants).as("CSV des locataires, reference par " + ROOT.relativize(tenantMaster)).isRegularFile();
        List<String> lines = Files.readAllLines(tenants, StandardCharsets.UTF_8).stream()
                .filter(line -> !line.isBlank())
                .toList();

        assertThat(lines).hasSize(2);
        assertThat(lines.get(1)).startsWith("graal-admin;");

        List<String> leaks = new ArrayList<>();
        for (Path csv : seedFiles()) {
            String content = Files.readString(csv, StandardCharsets.UTF_8);
            for (String demo : List.of("platform-demo-azure", "platform-bka-internal",
                    "e9427abe-017f-4185-8bcb-9f6bd8c8d1ea")) {
                if (content.contains(demo)) {
                    leaks.add(ROOT.relativize(csv) + " -> " + demo);
                }
            }
        }
        assertThat(leaks).as("locataires de demo du legacy restes dans le contexte graal").isEmpty();
    }

    // --- outillage -----------------------------------------------------------------------------

    /**
     * Les changelogs maitres que {@link GraalMigrations} joue, retrouves sur disque par leur NOM
     * (le chemin classpath de {@code GraalMigrations.MIGRATIONS}), ou qu'ils soient ranges : dans un
     * module {@code jdbc-*} aujourd'hui, dans {@code app} apres la fusion des poms. Un maitre
     * introuvable, ou present deux fois, fait echouer le test.
     */
    private static List<Path> masters() throws IOException {
        List<Path> masters = new ArrayList<>();
        for (GraalMigrations.Migration migration : GraalMigrations.MIGRATIONS) {
            masters.add(masterFile(migration.changeLog()));
        }
        return masters;
    }

    /** Le changelog maitre du schema {@code schema} ; le premier s'il y en a plusieurs (s_system). */
    private static Path master(String schema) throws IOException {
        for (GraalMigrations.Migration migration : GraalMigrations.MIGRATIONS) {
            if (migration.schema().equals(schema)) {
                return masterFile(migration.changeLog());
            }
        }
        throw new AssertionError("aucun changelog maitre pour " + schema);
    }

    private static List<Path> masterFilesOnDisk;

    private static synchronized Path masterFile(String changeLog) throws IOException {
        if (masterFilesOnDisk == null) {
            try (Stream<Path> walk = Files.walk(ROOT)) {
                masterFilesOnDisk = walk.filter(p -> p.getFileName().toString().endsWith("-master.xml"))
                        .filter(p -> !p.toString().contains("/target/"))
                        .filter(Files::isRegularFile)
                        .toList();
            }
        }
        String relative = "src/main/resources/" + changeLog.replaceFirst("^classpath:/?", "");
        List<Path> found = masterFilesOnDisk.stream()
                .filter(p -> p.toString().replace('\\', '/').endsWith("/" + relative))
                .toList();
        assertThat(found).as("%s sur disque sous %s", relative, ROOT).hasSize(1);
        return found.get(0);
    }

    /** {@code <racine>/db/changelog/<maitre>.xml} -> {@code <racine>} : la racine du classpath. */
    private static Path resourcesRoot(Path master) {
        return master.getParent().getParent().getParent();
    }

    /** Les CSV references par chaque maitre et par les changelogs qu'il inclut (meme repertoire). */
    private static Map<Path, Set<String>> referencedFilesByMaster() throws IOException {
        Map<Path, Set<String>> referenced = new LinkedHashMap<>();
        for (Path master : masters()) {
            Set<String> names = new TreeSet<>();
            for (Path changelog : withIncludes(master)) {
                Matcher matcher = REFERENCE.matcher(Files.readString(changelog, StandardCharsets.UTF_8));
                while (matcher.find()) {
                    names.add(matcher.group(1));
                }
            }
            referenced.put(master, names);
        }
        return referenced;
    }

    private static final Pattern INCLUDE = Pattern.compile("<include\\s+file=\"([^\"]+)\"\\s+relativeToChangelogFile=\"true\"");

    private static List<Path> withIncludes(Path master) throws IOException {
        List<Path> changelogs = new ArrayList<>();
        changelogs.add(master);
        Matcher matcher = INCLUDE.matcher(Files.readString(master, StandardCharsets.UTF_8));
        while (matcher.find()) {
            Path included = master.resolveSibling(matcher.group(1));
            assertThat(included).as("inclus par " + ROOT.relativize(master)).isRegularFile();
            changelogs.add(included);
        }
        return changelogs;
    }

    private static List<Path> seedFiles() throws IOException {
        try (Stream<Path> walk = Files.walk(ROOT)) {
            return walk.filter(Files::isRegularFile)
                    .filter(p -> !p.toString().contains("/target/"))
                    .filter(p -> p.getParent().getFileName().toString().equals(CONTEXT))
                    .filter(p -> p.toString().contains("/db/changelog/data/"))
                    .toList();
        }
    }
}
