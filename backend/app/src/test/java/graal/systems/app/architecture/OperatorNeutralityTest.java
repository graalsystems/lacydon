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
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * DP-1 (2026-11-12): the main code names NO host of an operator — no default image registry,
 * no server, no link. Before, {@code registry.example.com} was the default of ten files: graal could not
 * be installed elsewhere without recompiling. An operator's values live in THEIR deployment values
 * ({@code deploy/<chart>/values-<env>.yaml}), never in {@code src/main}. Tests may name some: they are
 * test data, set explicitly.
 */
class OperatorNeutralityTest {

    /** A host name under the domain of the operator of Operator's graal platform. */
    private static final Pattern OPERATOR_HOST = Pattern.compile("(?i)\\b[a-z0-9-]+(\\.[a-z0-9-]+)*\\.operator\\.com\\b");

    @Test
    @DisplayName("DP-1: no operator host (*.operator.com) in src/main, code, templates and configuration included")
    void noOperatorHostInMainSources() throws IOException {
        Path base = Path.of(System.getProperty("basedir", "."));
        List<Path> roots = List.of(base.resolve("src/main"), base.resolveSibling("protocol").resolve("src/main"));
        List<String> found = new ArrayList<>();
        int scanned = 0;
        for (Path root : roots) {
            if (!Files.isDirectory(root)) {
                continue;
            }
            try (Stream<Path> files = Files.walk(root)) {
                for (Path file : files.filter(Files::isRegularFile).toList()) {
                    String name = file.getFileName().toString();
                    if (name.endsWith(".png") || name.endsWith(".jpg") || name.endsWith(".ttf") || name.endsWith(".woff2")
                            || name.endsWith(".ico") || name.endsWith(".jar")) {
                        continue;
                    }
                    scanned++;
                    List<String> lines;
                    try {
                        lines = Files.readAllLines(file, StandardCharsets.UTF_8);
                    } catch (java.nio.charset.MalformedInputException e) {
                        continue;
                    } catch (IOException e) {
                        throw new UncheckedIOException(e);
                    }
                    for (int i = 0; i < lines.size(); i++) {
                        if (OPERATOR_HOST.matcher(lines.get(i)).find()) {
                            found.add(base.relativize(file) + ":" + (i + 1));
                        }
                    }
                }
            }
        }
        assertThat(scanned).as("files read under %s", roots).isGreaterThan(100);
        assertThat(found).as("operator hosts in the main code (set them in the deployment values)").isEmpty();
    }
}
