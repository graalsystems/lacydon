package graal.systems.app.nativeimage;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.junit.jupiter.api.Test;
import org.springframework.aot.hint.RuntimeHints;
import org.springframework.aot.hint.RuntimeHintsRegistrar;
import org.springframework.aot.hint.predicate.RuntimeHintsPredicates;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.core.io.support.SpringFactoriesLoader;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Les ressources que le binaire natif doit embarquer (ADR 0107 « Natif ») : chaque motif désigne une ressource réelle,
 * les ressources dont l'absence arrête le démarrage sont couvertes, et le registre est bien celui que l'AOT charge.
 */
class ClasspathResourceHintsTest {

    private final RuntimeHints hints = new RuntimeHints();

    ClasspathResourceHintsTest() {
        new ClasspathResourceHints().registerHints(this.hints, getClass().getClassLoader());
    }

    @Test
    void theResourcesReadAtStartupAreDeclared() {
        List.of("merged.yaml", "common-v100.yaml", "graal-defaults.yml",
                        "db/changelog/db.changelog-job-master.xml",
                        "templates/job.yaml.ftl", "lowcode/templates", "ai/lowcode-guide.txt",
                        "kernel/graal_kernel_server.py", "fonts/Metropolis-Regular.ttf", "api-docs/index.html",
                        "domain-blacklist.json", "META-INF/graal/runtime-flag-index.tsv")
                .forEach(resource -> assertThat(RuntimeHintsPredicates.resource().forResource(resource))
                        .as(resource).accepts(this.hints));
    }

    @Test
    void everyPatternMatchesARealResource() throws IOException {
        var resolver = new PathMatchingResourcePatternResolver(getClass().getClassLoader());
        for (String pattern : ClasspathResourceHints.PATTERNS) {
            if (pattern.startsWith("META-INF/graal/")) {
                continue; // écrit au build AOT seulement : absent du classpath de test
            }
            assertThat(resolver.getResources("classpath*:" + pattern)).as(pattern).isNotEmpty();
        }
    }

    /**
     * Le garde contre l'OUBLI (revue du 2026-11-07) : tout fichier des ressources sources de {@code app} et de
     * {@code protocol} est couvert par un motif, ou figure ci-dessous avec qui l'embarque. Un nouveau fichier ou dossier
     * de ressources fait échouer ce test tant qu'il n'est pas déclaré — sinon le binaire natif le dirait « absent » à
     * l'exécution, et lui seul.
     */
    @Test
    void everySourceResourceIsDeclaredOrNamedHere() throws IOException {
        // Embarqués par d'autres que ClasspathResourceHints : Boot (application*.yml, quand l'AOT tourne sur des classes
        // en répertoire), Spring et native-image (spring.factories, META-INF/spring/**, META-INF/services/**). Lus par
        // personne à l'exécution : README.md, openapi-merge.json (configuration de la fusion du contrat, dans protocol).
        List<String> elsewhere = List.of("application.yml", "README.md", "openapi-merge.json", "META-INF/spring.factories",
                "META-INF/spring/", "META-INF/services/");
        List<String> missing = new java.util.ArrayList<>();
        for (Path root : List.of(Path.of("src/main/resources"), Path.of("../protocol/src/main/resources"))) {
            assertThat(root).as("lancé depuis backend/app").isDirectory();
            try (Stream<Path> files = Files.walk(root)) {
                files.filter(Files::isRegularFile)
                        .map(f -> root.relativize(f).toString().replace('\\', '/'))
                        .filter(r -> elsewhere.stream().noneMatch(e -> e.endsWith("/") ? r.startsWith(e) : r.equals(e)))
                        .filter(r -> !RuntimeHintsPredicates.resource().forResource(r).test(this.hints))
                        .forEach(missing::add);
            }
        }
        assertThat(missing).as("ajouter un motif à ClasspathResourceHints.PATTERNS").isEmpty();
    }

    @Test
    void theRegistrarIsTheOneTheAotLoads() {
        assertThat(SpringFactoriesLoader.forResourceLocation("META-INF/spring/aot.factories")
                .load(RuntimeHintsRegistrar.class))
                .anyMatch(ClasspathResourceHints.class::isInstance);
    }
}
