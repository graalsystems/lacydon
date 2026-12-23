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
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code drop-first} PURGES THE DATABASE before replaying the changelogs. The legacy had it set to
 * {@code true} in four configurations (iam, firewall, notification, support);
 * {@code docs/relaunch-plan.md} §2 makes it a mandatory fix: "force to false
 * <strong>and test</strong>".
 *
 * <p>The guardrail of {@code ProtectedLiquibaseConfiguration} stops the application if
 * {@code drop-first} is true under a {@code dev}, {@code beta} or {@code prod} profile — but it does not
 * protect {@code local}, and it only applies to the {@code SpringLiquibase} it builds
 * itself. This test is the other half: no configuration of the repository, whatever the
 * profile, can ask for the purge anymore.</p>
 */
class LiquibaseNeverDropsFirstTest {

    private static final Path ROOT = Path.of(System.getProperty("rootroot.basedir", ".."));

    /** {@code drop-first: true} in YAML, {@code dropFirst=true} in properties, both spellings. */
    private static final Pattern YAML_DROP_FIRST =
            Pattern.compile("(?m)^\\s*drop-?[Ff]irst\\s*:\\s*(\\S+)");
    private static final Pattern PROPERTIES_DROP_FIRST =
            Pattern.compile("(?m)^\\s*[\\w.\\-]*drop-?[Ff]irst\\s*=\\s*(\\S+)");
    private static final Pattern JAVA_SET_DROP_FIRST =
            Pattern.compile("setDropFirst\\s*\\(\\s*true\\s*\\)");

    @Test
    @DisplayName("no configuration in the repository sets drop-first to true")
    void noConfigurationEnablesDropFirst() throws IOException {
        List<String> offenders = new ArrayList<>();
        List<String> declarations = new ArrayList<>();

        for (Path file : sources(".yml", ".yaml", ".properties")) {
            String content = Files.readString(file, StandardCharsets.UTF_8);
            Pattern pattern = file.toString().endsWith(".properties") ? PROPERTIES_DROP_FIRST : YAML_DROP_FIRST;
            Matcher matcher = pattern.matcher(content);
            while (matcher.find()) {
                declarations.add(ROOT.relativize(file) + " = " + matcher.group(1));
                if (!"false".equalsIgnoreCase(matcher.group(1))) {
                    offenders.add(ROOT.relativize(file) + " = " + matcher.group(1));
                }
            }
        }

        assertThat(offenders).as("configurations that purge the database").isEmpty();
        // Non-vacuity: if one day nobody declares the property anymore, this test proves nothing
        // and must say so. 17 declarations at 69f4023; workstream C3 removed the */server modules,
        // which carried 8 of them (platform-<ctx>.yml, never loaded by app). 9 remain:
        // application.yml of app and the 8 test configurations of the jdbc-* modules.
        assertThat(declarations).as("configurations that declare drop-first").hasSizeGreaterThanOrEqualTo(9);
    }

    @Test
    @DisplayName("no code forces setDropFirst(true)")
    void noCodeForcesDropFirst() throws IOException {
        List<String> offenders = new ArrayList<>();
        for (Path file : sources(".java")) {
            // This test carries the searched pattern in its own source.
            if (file.getFileName().toString().equals("LiquibaseNeverDropsFirstTest.java")) {
                continue;
            }
            if (JAVA_SET_DROP_FIRST.matcher(Files.readString(file, StandardCharsets.UTF_8)).find()) {
                offenders.add(ROOT.relativize(file).toString());
            }
        }
        assertThat(offenders).isEmpty();
    }

    private static List<Path> sources(String... suffixes) throws IOException {
        try (Stream<Path> walk = Files.walk(ROOT)) {
            return walk.filter(Files::isRegularFile)
                    .filter(p -> !p.toString().contains("/target/"))
                    .filter(p -> !p.toString().contains("/node_modules/"))
                    .filter(p -> Stream.of(suffixes).anyMatch(s -> p.getFileName().toString().endsWith(s)))
                    .toList();
        }
    }
}
