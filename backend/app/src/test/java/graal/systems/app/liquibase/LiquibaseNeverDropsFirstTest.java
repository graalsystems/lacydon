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
 * {@code drop-first} PURGE LA BASE avant de rejouer les changelogs. Le legacy l'avait a
 * {@code true} dans quatre configurations (iam, firewall, notification, support) ;
 * {@code docs/plan-relance.md} §2 en fait un correctif obligatoire : « forcer a false
 * <strong>et tester</strong> ».
 *
 * <p>Le garde-fou de {@code ProtectedLiquibaseConfiguration} arrete l'application si
 * {@code drop-first} est vrai sous un profil {@code dev}, {@code beta} ou {@code prod} — mais il ne
 * protege pas {@code local}, et il ne s'applique qu'au {@code SpringLiquibase} qu'il construit
 * lui-meme. Ce test-ci est l'autre moitie : plus aucune configuration du depot, quel que soit le
 * profil, ne peut demander la purge.</p>
 */
class LiquibaseNeverDropsFirstTest {

    private static final Path ROOT = Path.of(System.getProperty("rootroot.basedir", ".."));

    /** {@code drop-first: true} en YAML, {@code dropFirst=true} en properties, les deux orthographes. */
    private static final Pattern YAML_DROP_FIRST =
            Pattern.compile("(?m)^\\s*drop-?[Ff]irst\\s*:\\s*(\\S+)");
    private static final Pattern PROPERTIES_DROP_FIRST =
            Pattern.compile("(?m)^\\s*[\\w.\\-]*drop-?[Ff]irst\\s*=\\s*(\\S+)");
    private static final Pattern JAVA_SET_DROP_FIRST =
            Pattern.compile("setDropFirst\\s*\\(\\s*true\\s*\\)");

    @Test
    @DisplayName("aucune configuration du depot ne met drop-first a true")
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

        assertThat(offenders).as("configurations qui purgent la base").isEmpty();
        // Non vacuite : si un jour plus personne ne declare la propriete, ce test ne prouve plus
        // rien et doit le dire. 17 declarations a 69f4023 ; le chantier C3 a retire les modules
        // */server, qui en portaient 8 (platform-<ctx>.yml, jamais charges par app). Restent 9 :
        // application.yml d'app et les 8 configurations de test des modules jdbc-*.
        assertThat(declarations).as("configurations qui declarent drop-first").hasSizeGreaterThanOrEqualTo(9);
    }

    @Test
    @DisplayName("aucun code ne force setDropFirst(true)")
    void noCodeForcesDropFirst() throws IOException {
        List<String> offenders = new ArrayList<>();
        for (Path file : sources(".java")) {
            // Ce test-ci porte le motif recherche dans son propre source.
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
