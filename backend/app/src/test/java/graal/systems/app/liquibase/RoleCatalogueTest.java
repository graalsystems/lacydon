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
 * Le pont entre les identifiants de rôle <strong>écrits en dur dans le code</strong>
 * ({@link CommonRoles}) et le catalogue <strong>seedé par Liquibase</strong> (contexte
 * {@code graal}). Rien ne le vérifiait, et il n'y a <strong>aucune contrainte de clé étrangère</strong>
 * de {@code s_iam.role_assignment.role_id} vers {@code s_iam.role.id}.
 *
 * <h2>Ce que ce test aurait empêché</h2>
 * <p>Neuf constantes portaient un zéro de trop — {@code 0000-0000-0000-00044} au lieu de
 * {@code 0000-0000-0000-0044} — et ce sont exactement les neuf rôles attribués au
 * <strong>créateur</strong> d'une ressource. Mesuré le 2026-09-26 : créer une expérience posait une
 * affectation vers un rôle inexistant, puis <strong>toute</strong> requête sur cette expérience
 * rendait un <strong>500 anonyme</strong> ({@code NullPointerException: data}) — parce que le
 * {@code left join} de {@code findPermissionsForPrincipalAndResource} émettait un élément
 * {@code null}. Un identifiant faux ne se voit donc pas à la création, mais à la lecture suivante,
 * et sous la forme la moins lisible possible.
 *
 * @see graal.systems.app.liquibase.SeedGraalContextTest
 */
class RoleCatalogueTest {

    private static final Path ROOT = Path.of(System.getProperty("rootroot.basedir", ".."));
    private static final String CONTEXT = "graal";

    /** Le format du catalogue : {@code 0000-0000-0000-} puis EXACTEMENT quatre caractères. */
    private static final Pattern ID = Pattern.compile("0000-0000-0000-[0-9]{4}");

    @Test
    @DisplayName("les identifiants de CommonRoles respectent le format du catalogue (4 caracteres, pas 5)")
    void everyIdIsWellFormed() {
        Map<String, String> offenders = new TreeMap<>();
        Map<String, String> constants = constants();
        for (Map.Entry<String, String> entry : constants.entrySet()) {
            if (!ID.matcher(entry.getValue()).matches()) {
                offenders.put(entry.getKey(), entry.getValue());
            }
        }
        assertThat(offenders).as("identifiants hors format 0000-0000-0000-XXXX").isEmpty();
        assertThat(constants).as("constantes de CommonRoles").hasSizeGreaterThanOrEqualTo(46);
    }

    @Test
    @DisplayName("deux constantes ne designent jamais le meme role")
    void idsAreDistinct() {
        Map<String, List<String>> byId = new TreeMap<>();
        constants().forEach((name, id) -> byId.computeIfAbsent(id, k -> new ArrayList<>()).add(name));
        Map<String, List<String>> duplicates = new TreeMap<>();
        byId.forEach((id, names) -> {
            if (names.size() > 1) {
                duplicates.put(id, names);
            }
        });
        assertThat(duplicates).as("identifiants portes par plusieurs constantes").isEmpty();
    }

    @Test
    @DisplayName("chaque role nomme par le code existe dans le catalogue seede du contexte graal")
    void everyIdExistsInTheSeed() throws IOException {
        Set<String> seeded = seededRoles();
        assertThat(seeded).as("roles seedes dans le contexte graal").hasSizeGreaterThanOrEqualTo(49);

        Map<String, String> missing = new TreeMap<>();
        constants().forEach((name, id) -> {
            if (!seeded.contains(id)) {
                missing.put(name, id);
            }
        });
        assertThat(missing)
                .as("roles nommes par CommonRoles et absents de s_iam.role — aucune cle etrangere ne les refuserait")
                .isEmpty();
    }

    @Test
    @DisplayName("chaque role nomme par le code porte au moins une permission")
    void everyIdCarriesAtLeastOnePermission() throws IOException {
        Map<String, Integer> permissions = permissionsByRole();

        Map<String, String> barren = new TreeMap<>();
        constants().forEach((name, id) -> {
            if (permissions.getOrDefault(id, 0) == 0) {
                barren.put(name, id);
            }
        });
        // Un role sans permission n'accorde rien : l'attribuer au createur d'une ressource lui
        // donne l'illusion d'un droit. Avant le correctif SQL, c'etait meme un 500.
        assertThat(barren).as("roles nommes par le code sans aucune ligne dans s_iam.permission").isEmpty();
    }

    @Test
    @DisplayName("les roles du catalogue SANS permission sont connus et nommes")
    void barrenSeededRolesAreKnown() throws IOException {
        Map<String, Integer> permissions = permissionsByRole();
        Set<String> barren = new TreeSet<>();
        for (String role : seededRoles()) {
            if (permissions.getOrDefault(role, 0) == 0) {
                barren.add(role);
            }
        }
        // Catalog Owner / Contributor / Reader (0047-0049) etaient seedes SANS permission : les
        // lignes `/catalog/*` d'update-0.6 visaient les roles Experience 0044-0046. Rebranches le
        // 2026-09-30 (RBAC du catalogue, iam-updates-0.9 pour une base deja seedee) : plus aucun
        // role du seed n'est sterile. Le `and a.permission is not null` de
        // R2DbcRoleRepositoryAdapterImpl reste la garde du cas.
        assertThat(barren).isEmpty();
    }

    // --- outillage -----------------------------------------------------------------------------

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
    @DisplayName("les roles de projet voient les workflows du projet (2026-12-11)")
    void projectRolesReadWorkflows() throws IOException {
        // Un Project Owner voyait les jobs de son projet, pas ses workflows : aucun role de projet ne portait /workflow/*.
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
