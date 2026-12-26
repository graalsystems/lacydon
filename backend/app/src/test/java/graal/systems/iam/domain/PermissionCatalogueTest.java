package graal.systems.iam.domain;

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
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

class PermissionCatalogueTest {

    private static final Path SEEDS = Path.of("src/main/resources/db/changelog/data/graal");

    /** What built-in roles carry and a custom role is not offered (see {@link PermissionCatalogue}). */
    private static final Pattern NOT_OFFERED = Pattern.compile(
            "/\\*|/[a-z-]+/\\*|/[a-z-]+/(admin|inspect)|/infrastructure/execute|/enrollment/edit"
                    + "|/group/(create|edit|delete|grant)|/identity-provider/(create|edit)|/role/delete");

    @Test
    @DisplayName("every permission of the built-in roles is in the catalogue, or is one that is deliberately not offered")
    void builtInPermissionsAreKnown() throws IOException {
        Set<String> unknown = new TreeSet<>();
        try (Stream<Path> files = Files.list(SEEDS)) {
            for (Path file : files.filter(f -> f.getFileName().toString().endsWith("permission.csv")).toList()) {
                Files.readAllLines(file).stream().skip(1).filter(line -> !line.isBlank())
                        .map(line -> line.substring(line.lastIndexOf(';') + 1).trim())
                        .filter(p -> !PermissionCatalogue.permissions().contains(p) && !NOT_OFFERED.matcher(p).matches())
                        .forEach(unknown::add);
            }
        }
        assertThat(unknown).isEmpty();
    }

    @Test
    @DisplayName("a custom role can carry the right to cancel a run")
    void cancellingCanBeGranted() {
        assertThat(PermissionCatalogue.permissions()).contains("/run/cancel");
    }

    @Test
    @DisplayName("no offered permission writes a group, an identity provider, a role or the tenant")
    void noOtherDoorToAdministration() {
        assertThat(PermissionCatalogue.permissions())
                .noneMatch(p -> p.matches("/(group|identity-provider|role|tenant)/(?!read$).*"));
    }

    @Test
    @DisplayName("no permission is listed twice")
    void distinct() {
        assertThat(PermissionCatalogue.permissions()).doesNotHaveDuplicates()
                .allMatch(p -> p.matches("/[a-z-]+/[a-z]+"));
    }
}
