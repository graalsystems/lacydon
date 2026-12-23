package graal.systems.app.liquibase;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.security.rbac.CommonRoles;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The bridge between the role identifiers <strong>hard-coded in the code</strong>
 * ({@link CommonRoles}) and the catalog <strong>seeded by Liquibase</strong> (context
 * {@code graal}). Nothing checked it, and there is <strong>no foreign key constraint</strong>
 * from {@code s_iam.role_assignment.role_id} to {@code s_iam.role.id}.
 *
 * <h2>What this test would have prevented</h2>
 * <p>Nine constants carried one zero too many — {@code 0000-0000-0000-00044} instead of
 * {@code 0000-0000-0000-0044} — and they are exactly the nine roles granted to the
 * <strong>creator</strong> of a resource. Measured on 2026-09-26: creating an experiment set an
 * assignment to a nonexistent role, then <strong>every</strong> request on that experiment
 * returned an <strong>anonymous 500</strong> ({@code NullPointerException: data}) — because the
 * {@code left join} of {@code findPermissionsForPrincipalAndResource} emitted a
 * {@code null} element. A wrong identifier therefore does not show at creation, but at the next read,
 * and in the least readable form possible.
 *
 * @see graal.systems.app.liquibase.SeedGraalContextTest
 */
class RoleCatalogueTest {

    private static final Path ROOT = Path.of(System.getProperty("rootroot.basedir", ".."));
    private static final String CONTEXT = "graal";

    /** The catalog format: {@code 0000-0000-0000-} then EXACTLY four characters. */
    private static final Pattern ID = Pattern.compile("0000-0000-0000-[0-9]{4}");

    @Test
    @DisplayName("the CommonRoles identifiers respect the catalog format (4 characters, not 5)")
    void everyIdIsWellFormed() {
        Map<String, String> offenders = new TreeMap<>();
        Map<String, String> constants = constants();
        for (Map.Entry<String, String> entry : constants.entrySet()) {
            if (!ID.matcher(entry.getValue()).matches()) {
                offenders.put(entry.getKey(), entry.getValue());
            }
        }
        assertThat(offenders).as("identifiers not in the 0000-0000-0000-XXXX format").isEmpty();
        assertThat(constants).as("constants of CommonRoles").hasSizeGreaterThanOrEqualTo(46);
    }

    @Test
    @DisplayName("two constants never designate the same role")
    void idsAreDistinct() {
        Map<String, List<String>> byId = new TreeMap<>();
        constants().forEach((name, id) -> byId.computeIfAbsent(id, k -> new ArrayList<>()).add(name));
        Map<String, List<String>> duplicates = new TreeMap<>();
        byId.forEach((id, names) -> {
            if (names.size() > 1) {
                duplicates.put(id, names);
            }
        });
        assertThat(duplicates).as("identifiers carried by several constants").isEmpty();
    }

    @Test
    @DisplayName("every role named by the code exists in the seeded catalog of the graal context")
    void everyIdExistsInTheSeed() throws IOException {
        Set<String> seeded = seededRoles();
        assertThat(seeded).as("roles seeded in the graal context").hasSizeGreaterThanOrEqualTo(49);

        Map<String, String> missing = new TreeMap<>();
        constants().forEach((name, id) -> {
            if (!seeded.contains(id)) {
                missing.put(name, id);
            }
        });
        assertThat(missing)
                .as("roles named by CommonRoles and absent from s_iam.role — no foreign key would refuse them")
                .isEmpty();
    }

    @Test
    @DisplayName("every role named by the code carries at least one permission")
    void everyIdCarriesAtLeastOnePermission() throws IOException {
        Map<String, Integer> permissions = permissionsByRole();

        Map<String, String> barren = new TreeMap<>();
        constants().forEach((name, id) -> {
            if (permissions.getOrDefault(id, 0) == 0) {
                barren.put(name, id);
            }
        });
        // A role without permission grants nothing: granting it to the creator of a resource gives
        // them the illusion of a right. Before the SQL fix, it was even a 500.
        assertThat(barren).as("roles named by the code without any row in s_iam.permission").isEmpty();
    }

    @Test
    @DisplayName("the catalog roles WITHOUT a permission are known and named")
    void barrenSeededRolesAreKnown() throws IOException {
        Map<String, Integer> permissions = permissionsByRole();
        Set<String> barren = new TreeSet<>();
        for (String role : seededRoles()) {
            if (permissions.getOrDefault(role, 0) == 0) {
                barren.add(role);
            }
        }
        // Catalog Owner / Contributor / Reader (0047-0049) were seeded WITHOUT permission: the
        // `/catalog/*` lines of update-0.6 targeted the Experience roles 0044-0046. Rewired on
        // 2026-09-30 (catalog RBAC, iam-updates-0.9 for an already seeded database): no role
        // of the seed is barren anymore. The `and a.permission is not null` of
        // R2DbcRoleRepositoryAdapterImpl remains the guard of the case.
        assertThat(barren).isEmpty();
    }

    // --- tooling -----------------------------------------------------------------------------

    private static Map<String, String> constants() {
        Map<String, String> constants = new LinkedHashMap<>();
        for (Field field : CommonRoles.class.getDeclaredFields()) {
            if (Modifier.isStatic(field.getModifiers()) && field.getType() == String.class) {
                try {
                    constants.put(field.getName(), (String) field.get(null));
                } catch (IllegalAccessException e) {
                    throw new AssertionError(e);
                }
            }
        }
        return constants;
    }

    @Test
    @DisplayName("the project roles see the project's workflows (2026-12-11)")
    void projectRolesReadWorkflows() throws IOException {
        // A Project Owner saw the jobs of their project, not its workflows: no project role carried /workflow/*.
        Map<String, Set<String>> granted = new TreeMap<>();
        for (Path csv : seedFiles("-data-permission.csv")) {
            for (String line : rows(csv)) {
                String[] cells = line.split(";");
                if (cells.length >= 3) {
                    granted.computeIfAbsent(cells[1], k -> new TreeSet<>()).add(cells[2]);
                }
            }
        }
        assertThat(granted.get("0000-0000-0000-0004")).as("Project Owner").contains("/workflow/*");
        assertThat(granted.get("0000-0000-0000-0005")).as("Project Contributor")
                .contains("/workflow/read", "/workflow/edit", "/workflow/delete")
                .doesNotContain("/workflow/*", "/workflow/grant", "/workflow/create");
        assertThat(granted.get("0000-0000-0000-0007")).as("Project Reader").contains("/workflow/read")
                .doesNotContain("/workflow/*", "/workflow/edit", "/workflow/delete");
    }

    private static Set<String> seededRoles() throws IOException {
        Set<String> roles = new TreeSet<>();
        for (Path csv : seedFiles("-data-role.csv")) {
            for (String line : rows(csv)) {
                roles.add(line.split(";")[0]);
            }
        }
        return roles;
    }

    private static Map<String, Integer> permissionsByRole() throws IOException {
        Map<String, Integer> counts = new TreeMap<>();
        for (Path csv : seedFiles("-data-permission.csv")) {
            for (String line : rows(csv)) {
                String[] cells = line.split(";");
                if (cells.length >= 2) {
                    counts.merge(cells[1], 1, Integer::sum);
                }
            }
        }
        return counts;
    }

    private static List<String> rows(Path csv) throws IOException {
        List<String> lines = Files.readAllLines(csv, StandardCharsets.UTF_8);
        return lines.stream().skip(1).filter(line -> !line.isBlank()).toList();
    }

    private static List<Path> seedFiles(String suffix) throws IOException {
        try (Stream<Path> walk = Files.walk(ROOT)) {
            return walk.filter(Files::isRegularFile)
                    .filter(p -> !p.toString().contains("/target/"))
                    .filter(p -> p.getParent().getFileName().toString().equals(CONTEXT))
                    .filter(p -> p.toString().contains("/db/changelog/data/"))
                    .filter(p -> p.getFileName().toString().endsWith(suffix))
                    .toList();
        }
    }
}
