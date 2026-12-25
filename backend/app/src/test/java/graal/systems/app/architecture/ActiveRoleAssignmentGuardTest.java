package graal.systems.app.architecture;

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
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ADR 0134: a role assignment may have ended. A query that DECIDES something reads
 * {@code s_iam.active_role_assignment}; reading the table would keep granting a right past its date, and
 * nothing would show it. Only the management of the assignments and their purge read the table: they are
 * listed here, one method at a time, so that a query added later has to choose.
 */
class ActiveRoleAssignmentGuardTest {

    private static final Path SOURCES = Path.of("src/main/java");

    /** A read of the table ({@code delete from} is not one: a deletion must reach the expired rows too). */
    private static final Pattern READ = Pattern.compile(
            "(?<!delete )\\b(?:from|join)\\s+(?:s_iam\\.)?role_assignment\\b", Pattern.CASE_INSENSITIVE);

    private static final Pattern METHOD = Pattern.compile(
            "^ {4}(?:public |protected |private )?(?:static )?[\\w<>\\[\\], ?.]+ (\\w+)\\(", Pattern.MULTILINE);

    private static final String ADAPTER = "graal/systems/iam/jdbc/R2DbcRoleRepositoryAdapterImpl.java#";

    /** {@code file#method} → why it may read the expired rows. */
    static final Map<String, String> MANAGEMENT = Map.of(
            ADAPTER + "findRoleAssignmentById", "management: an expired assignment is read back and revoked",
            ADAPTER + "findRolesAssignedForResource", "management: the list of a resource shows the expired rows",
            ADAPTER + "findRolesAssignment", "management: the list of the tenant shows the expired rows",
            ADAPTER + "findTenantsWithAdministratorExpired", "the leader sweep looks for what has expired");

    @Test
    @DisplayName("only the management of assignments reads s_iam.role_assignment; decisions read the active view")
    void decisionsReadTheActiveView() throws IOException {
        Map<String, Integer> direct = new TreeMap<>();
        try (Stream<Path> files = Files.walk(SOURCES)) {
            files.filter(p -> p.toString().endsWith(".java")).forEach(file -> scan(file, direct));
        }
        assertThat(direct.keySet())
                .as("direct reads of s_iam.role_assignment: a decision reads s_iam.active_role_assignment")
                .containsExactlyInAnyOrderElementsOf(MANAGEMENT.keySet());
    }

    @Test
    @DisplayName("the pattern sees the reads it guards, and not the view nor a deletion")
    void thePatternSeesAReader() {
        assertThat(READ.matcher("select 1 from s_iam.role_assignment ra").find()).isTrue();
        assertThat(READ.matcher("left join s_iam.role_assignment as ra").find()).isTrue();
        assertThat(READ.matcher("FROM role_assignment").find()).isTrue();
        assertThat(READ.matcher("select 1 from s_iam.active_role_assignment ra").find()).isFalse();
        assertThat(READ.matcher("delete from s_iam.role_assignment where id = :id").find()).isFalse();
    }

    private static void scan(Path file, Map<String, Integer> direct) {
        String source;
        try {
            source = Files.readString(file);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        // Comments may name the table; string concatenations are joined so that a split query is still seen.
        String code = source.replaceAll("(?s)/\\*.*?\\*/", "").replaceAll("(?m)^\\s*//.*$", "")
                .replaceAll("\"\\s*\\+\\s*\"", "");
        Matcher read = READ.matcher(code);
        while (read.find()) {
            String method = "?";
            Matcher declaration = METHOD.matcher(code).region(0, read.start());
            while (declaration.find()) {
                method = declaration.group(1);
            }
            direct.merge(SOURCES.relativize(file).toString() + "#" + method, 1, Integer::sum);
        }
    }
}
