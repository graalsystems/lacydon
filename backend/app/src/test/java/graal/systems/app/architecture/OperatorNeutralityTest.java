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
 * DP-1 (2026-11-12) : le code principal ne nomme AUCUN hôte d'un exploitant — ni registre d'images par défaut,
 * ni serveur, ni lien. Avant, {@code registry.example.com} était le défaut de dix fichiers : graal ne
 * s'installait pas ailleurs sans recompiler. Les valeurs d'un exploitant vivent dans SES valeurs de déploiement
 * ({@code deploy/<chart>/values-<env>.yaml}), jamais dans {@code src/main}. Les tests peuvent en citer : ce sont des
 * données d'essai, posées explicitement.
 */
class OperatorNeutralityTest {

    /** Un nom d'hôte sous le domaine de l'exploitant de la plateforme graal de Operateur. */
    private static final Pattern OPERATOR_HOST = Pattern.compile("(?i)\\b[a-z0-9-]+(\\.[a-z0-9-]+)*\\.operateur\\.com\\b");

    @Test
    @DisplayName("DP-1 : aucun hôte d'exploitant (*.operateur.com) dans src/main, code, gabarits et configuration compris")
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
        assertThat(scanned).as("fichiers lus sous %s", roots).isGreaterThan(100);
        assertThat(found).as("hôtes d'exploitant dans le code principal (les poser dans les valeurs de déploiement)").isEmpty();
    }
}
