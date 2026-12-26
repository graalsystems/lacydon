package graal.systems.iam.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.iam.adapter.HeldPermission;
import graal.systems.security.rbac.CommonActions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

class SharingRightsTest {

    private static final Path MAIN = Path.of("src/main/java");
    private static final Path CHANGELOGS = Path.of("src/main/resources/db/changelog");

    /** Writing groups, identity providers and roles: checked, never offered to a custom role. */
    private static final Set<String> ADMINISTRATION = Set.of("/group/create", "/group/edit", "/group/delete",
            "/group/grant", "/identity-provider/create", "/identity-provider/edit", "/role/delete");

    private static HeldPermission held(String permission) {
        return new HeldPermission(permission, null);
    }

    private static List<HeldPermission> holding(String... permissions) {
        return Arrays.stream(permissions).map(SharingRightsTest::held).toList();
    }

    @Test
    @DisplayName("a wildcard of the role is covered only by a wildcard at least as wide")
    void wildcards() {
        assertThat(SharingRights.missing(List.of("/job/*"), holding("/job/read", "/job/edit", "/job/grant")))
                .containsExactly("/job/*");
        assertThat(SharingRights.missing(List.of("/*"), holding("/job/*", "/bucket/*"))).containsExactly("/*");
        assertThat(SharingRights.missing(List.of("/job/*", "/job/read"), holding("/job/*"))).isEmpty();
        assertThat(SharingRights.missing(List.of("/job/*", "/*", "/job/read"), holding("/*"))).isEmpty();
    }

    @Test
    @DisplayName("inert permissions are ignored; anything else not held is missing, unknown ones too")
    void inertAndUnknown() {
        assertThat(SharingRights.missing(List.of("/job/read", "/job/inspect"), holding("/job/read"))).isEmpty();
        assertThat(SharingRights.missing(List.of("/job/read", "/job/teleport", "/bucket/edit"), holding("/job/read")))
                .containsExactly("/bucket/edit", "/job/teleport");
    }

    @Test
    @DisplayName("the limit is the soonest of what is drawn on, each counted with its latest end")
    void time() {
        Instant monday = Instant.parse("2030-01-07T00:00:00Z");
        Instant friday = Instant.parse("2030-01-11T00:00:00Z");
        List<String> role = List.of("/bucket/read", "/bucket/inspect-nothing");
        List<HeldPermission> held = new ArrayList<>(List.of(
                new HeldPermission("/bucket/grant", friday), new HeldPermission("/bucket/read", monday),
                new HeldPermission("/bucket/inspect-nothing", friday)));
        assertThat(SharingRights.latestEnd("/bucket/grant", role, held)).isEqualTo(monday);

        held.add(new HeldPermission("/bucket/*", friday));
        assertThat(SharingRights.latestEnd("/bucket/grant", role, held)).isEqualTo(friday);

        held.add(held("/*"));
        assertThat(SharingRights.latestEnd("/bucket/grant", role, held)).isNull();

        // An inert permission is not drawn on.
        assertThat(SharingRights.latestEnd("/job/grant", List.of("/job/inspect"),
                List.of(new HeldPermission("/job/grant", friday)))).isEqualTo(friday);
    }

    @Test
    @DisplayName("every permission of a built-in role is a wildcard, offered, an administration one or listed inert")
    void nothingUnknownInTheBuiltInRoles() throws IOException {
        Set<String> seeded = seededPermissions();
        assertThat(seeded).contains("/job/inspect", "/catalog/admin");
        assertThat(seeded.stream()
                .filter(p -> !p.endsWith("*") && !PermissionCatalogue.permissions().contains(p)
                        && !ADMINISTRATION.contains(p) && !SharingRights.INERT.contains(p)))
                .isEmpty();
        // Nothing listed that no built-in role carries, or that a custom role can carry.
        assertThat(seeded).containsAll(SharingRights.INERT);
        assertThat(PermissionCatalogue.permissions()).doesNotContainAnyElementsOf(SharingRights.INERT);
    }

    @Test
    @DisplayName("no inert permission is asked for anywhere in the code, by its text or by its constant")
    void inertPermissionsAreNeverAsked() throws Exception {
        List<String> constants = new ArrayList<>();
        for (Field field : CommonActions.class.getFields()) {
            if (Modifier.isStatic(field.getModifiers()) && SharingRights.INERT.contains(String.valueOf(field.get(null)))) {
                constants.add(field.getName());
            }
        }
        assertThat(constants).contains("JOB_INSPECT", "INFRASTRUCTURE_EXECUTE");
        Set<String> asked = new TreeSet<>();
        try (Stream<Path> files = Files.walk(MAIN)) {
            for (Path file : files.filter(f -> f.toString().endsWith(".java"))
                    .filter(f -> !f.endsWith("CommonActions.java") && !f.endsWith("SharingRights.java")).toList()) {
                String code = Files.readString(file).replaceAll("(?s)/\\*\\*?.*?\\*/", "").replaceAll("(?m)^\\s*//.*$", "");
                SharingRights.INERT.stream().filter(p -> code.contains("\"" + p + "\"")).forEach(asked::add);
                constants.stream().filter(c -> Pattern.compile("\\b" + c + "\\b").matcher(code).find()).forEach(asked::add);
            }
        }
        assertThat(asked).isEmpty();
    }

    private static Set<String> seededPermissions() throws IOException {
        Set<String> seeded = new TreeSet<>();
        try (Stream<Path> files = Files.walk(CHANGELOGS)) {
            for (Path file : files.filter(Files::isRegularFile).toList()) {
                String name = file.getFileName().toString();
                if (name.endsWith("permission.csv")) {
                    Files.readAllLines(file).stream().skip(1).filter(line -> !line.isBlank())
                            .forEach(line -> seeded.add(line.substring(line.lastIndexOf(';') + 1).trim()));
                } else if (name.startsWith("db.changelog-iam")) {
                    Matcher inserted = Pattern.compile("'(/[a-z*-]+(/[a-z*]+)?)'").matcher(Files.readString(file));
                    while (inserted.find()) {
                        seeded.add(inserted.group(1));
                    }
                }
            }
        }
        return seeded;
    }
}
