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
 * The <strong>{@code graal}</strong> seed context — a mandatory fix of the plan
 * ({@code docs/relaunch-plan.md} §2: "clean graal seed context").
 *
 * <h2>Why no legacy context was suitable</h2>
 * <ul>
 *   <li><strong>{@code prod} is broken</strong>: the changelogs reference 47 CSVs per context,
 *       {@code data/prod/} only contains 17. 30 are missing (14 iam, 14 system, 2 billing), and a
 *       {@code loadUpdateData} on a missing file makes the migration fail. Measurement current at
 *       the time this test was written.</li>
 *   <li><strong>{@code local}, {@code dev}, {@code staging}, {@code beta} carry the legacy's demo
 *       tenants</strong> (platform-demo-azure, platform-bka-internal…), users
 *       with passwords, secrets, and above all {@code ${S3_ACCESS_KEY_ID}} that Liquibase
 *       <strong>does not substitute</strong>: these are changelog parameters, not the
 *       environment. The literal string would go into the database (handoff J2, §2 point 7).</li>
 * </ul>
 *
 * <p>{@code graal} therefore only contains <strong>reference data</strong>: the roles and
 * their permissions, the instance types, the runtime versions, the default quotas, and the
 * platform tenant {@code graal-admin}. Everything else is a header-only file — present,
 * so that the migration passes, and empty, so that it invents nothing.</p>
 */
class SeedGraalContextTest {

    private static final Path ROOT = Path.of(System.getProperty("rootroot.basedir", ".."));
    private static final String CONTEXT = "graal";

    private static final Pattern REFERENCE =
            Pattern.compile("file=\"db/changelog/data/\\$\\{context}/([^\"]+)\"");
    private static final Pattern DECLARATION =
            Pattern.compile("<property name=\"context\" value=\"graal\" context=\"graal\"/>");

    /** These tables MUST stay empty: demo tenants, secrets, or operating data. */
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

    /** These tables MUST carry rows: without them, RBAC and the scheduler have nothing. */
    private static final Set<String> MUST_HAVE_ROWS = Set.of(
            "init-data-role.csv", "init-data-permission.csv",
            "updates-0.5-data-instance_type.csv", "updates-0.2-data-runtime_version.csv",
            "init-data-tenant.csv");

    @Test
    @DisplayName("every CSV referenced by a changelog exists in the graal context")
    void everyReferencedFileExists() throws IOException {
        Map<Path, Set<String>> referenced = referencedFilesByMaster();
        // The nine master changelogs that the application runs (GraalMigrations) are all found
        // on disk: if one disappears (module moved, merge of the poms), this test says so instead
        // of checking the other eight silently.
        assertThat(referenced).as("master changelogs played by GraalMigrations").hasSize(GraalMigrations.MIGRATIONS.size());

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
        assertThat(missing).as("CSVs missing from the graal context").isEmpty();
        assertThat(total).as("CSVs referenced by context").isGreaterThanOrEqualTo(47);
    }

    @Test
    @DisplayName("the graal context is declared in each master changelog")
    void theContextIsDeclared() throws IOException {
        List<String> undeclared = new ArrayList<>();
        List<Path> masters = masters();
        assertThat(masters).as("master changelogs played by GraalMigrations").hasSize(GraalMigrations.MIGRATIONS.size());
        for (Path master : masters) {
            if (!DECLARATION.matcher(Files.readString(master, StandardCharsets.UTF_8)).find()) {
                undeclared.add(ROOT.relativize(master).toString());
            }
        }
        assertThat(undeclared).isEmpty();
    }

    @Test
    @DisplayName("no ${...} placeholder: Liquibase does not substitute the environment")
    void noPlaceholderSurvives() throws IOException {
        List<String> offenders = new ArrayList<>();
        List<Path> seeds = seedFiles();
        assertThat(seeds).as("CSVs of the graal context (the test must not run on nothing)").hasSizeGreaterThanOrEqualTo(47);
        for (Path csv : seeds) {
            if (Files.readString(csv, StandardCharsets.UTF_8).contains("${")) {
                offenders.add(ROOT.relativize(csv).toString());
            }
        }
        assertThat(offenders).isEmpty();
    }

    @Test
    @DisplayName("the demo and secret tables are empty, the reference tables are not")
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
                    notEmpty.add(ROOT.relativize(csv) + " (" + rows + " lines)");
                }
            } else if (MUST_HAVE_ROWS.contains(name)) {
                checkedRows++;
                if (rows <= 0) {
                    empty.add(ROOT.relativize(csv).toString());
                }
            }
        }

        assertThat(notEmpty).as("tables that must remain empty").isEmpty();
        assertThat(empty).as("empty reference tables").isEmpty();
        assertThat(checkedEmpty).isGreaterThanOrEqualTo(MUST_BE_EMPTY.size());
        assertThat(checkedRows).isGreaterThanOrEqualTo(MUST_HAVE_ROWS.size());
    }

    @Test
    @DisplayName("the only seeded tenant is graal-admin, and no row carries a demo tenant")
    void onlyThePlatformTenantIsSeeded() throws IOException {
        // Found through the master changelog of the s_tenant schema, not through a Maven module path:
        // the merge of the poms (C8) will move the file, not the changelog that references it.
        Path tenantMaster = master("s_tenant");
        Path tenants = resourcesRoot(tenantMaster).resolve("db/changelog/data/" + CONTEXT + "/init-data-tenant.csv");
        assertThat(tenants).as("tenants CSV, referenced by " + ROOT.relativize(tenantMaster)).isRegularFile();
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
        assertThat(leaks).as("legacy demo tenants left in the graal context").isEmpty();
    }

    // --- tooling -----------------------------------------------------------------------------

    /**
     * The master changelogs that {@link GraalMigrations} runs, found on disk by their NAME
     * (the classpath path of {@code GraalMigrations.MIGRATIONS}), wherever they are filed: in a
     * {@code jdbc-*} module today, in {@code app} after the merge of the poms. A master
     * not found, or present twice, makes the test fail.
     */
    private static List<Path> masters() throws IOException {
        List<Path> masters = new ArrayList<>();
        for (GraalMigrations.Migration migration : GraalMigrations.MIGRATIONS) {
            masters.add(masterFile(migration.changeLog()));
        }
        return masters;
    }

    /** The master changelog of schema {@code schema}; the first one if there are several (s_system). */
    private static Path master(String schema) throws IOException {
        for (GraalMigrations.Migration migration : GraalMigrations.MIGRATIONS) {
            if (migration.schema().equals(schema)) {
                return masterFile(migration.changeLog());
            }
        }
        throw new AssertionError("no master changelog for " + schema);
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
        assertThat(found).as("%s on disk under %s", relative, ROOT).hasSize(1);
        return found.get(0);
    }

    /** {@code <root>/db/changelog/<maitre>.xml} -> {@code <root>}: the classpath root. */
    private static Path resourcesRoot(Path master) {
        return master.getParent().getParent().getParent();
    }

    /** The CSVs referenced by each master and by the changelogs it includes (same directory). */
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
            assertThat(included).as("included by " + ROOT.relativize(master)).isRegularFile();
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
