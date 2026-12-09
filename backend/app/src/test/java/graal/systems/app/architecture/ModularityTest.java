package graal.systems.app.architecture;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.app.Garde;
import com.tngtech.archunit.core.domain.JavaClass;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.modulith.core.ApplicationModule;
import org.springframework.modulith.core.ApplicationModuleDependency;
import org.springframework.modulith.core.ApplicationModules;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Les frontieres entre contextes, verifiees par <strong>Spring Modulith</strong> — pour remplacer
 * la frontiere Maven avant la fusion des poms (C8). Chantier C7 de la revue du 2026-09-27.
 *
 * <h2>Le decoupage</h2>
 * <p>{@code ApplicationModules.of("graal.systems")}, en ignorant {@code graal.systems.app} : c'est
 * l'assemblage, le seul endroit ou les contextes se rencontrent (les ponts de
 * {@code graal.systems.app.bridge}). Un module par sous-paquet direct ; la plateforme est ouverte,
 * un contexte n'expose que son API hexagonale ({@link GraalModuleDetectionStrategy}).</p>
 *
 * <h2>Trois regles</h2>
 * <ol>
 *   <li><strong>Un contexte ne depend que de la plateforme</strong>, jamais d'un autre contexte :
 *       un contexte qui a besoin d'un autre passe par un pont d'{@code app}. C'est
 *       l'{@code allowedDependencies} que la revue voulait, calcule ici sans annotation.</li>
 *   <li><strong>La plateforme ne depend d'aucun contexte.</strong></li>
 *   <li><strong>Modulith ne releve aucun ecart nouveau</strong> ({@code detectViolations} : cycles,
 *       acces a un type interne, injection par champ). Les ecarts d'aujourd'hui sont figes dans
 *       {@value #MODULITH_ECARTS} et ne peuvent que baisser ({@link Ratchet}).</li>
 * </ol>
 */
@Garde
class ModularityTest {

    static final String MODULITH_ECARTS = "src/test/resources/architecture/modulith-ecarts.txt";
    static final String DEPENDANCES_ECARTS = "src/test/resources/architecture/dependances-entre-contextes.txt";

    /** Les numeros de ligne changent a chaque edition d'un fichier : on les retire des ecarts. */
    private static final Pattern LINE = Pattern.compile("\\((\\w+\\.java):\\d+\\)");

    private static ApplicationModules modules;

    @BeforeAll
    static void modules() {
        System.setProperty("spring.modulith.detection-strategy", GraalModuleDetectionStrategy.class.getName());
        // D3 (2026-09-30) : graal.systems.mlflow (l'ancien wrapper-mlflow, ignore ici depuis C8) est
        // retire ; le proxy MLflow vit dans le contexte system (graal.systems.system.api.mlflow).
        modules = ApplicationModules.of("graal.systems", JavaClass.Predicates.resideInAPackage("graal.systems.app.."));
    }

    @Test
    @DisplayName("les modules detectes sont la plateforme et les dix contextes (ai depuis l ADR 0080), ni plus ni moins")
    void theModulesAreThePlatformAndTheNineContexts() {
        Set<String> names = modules.stream().map(m -> m.getIdentifier().toString()).collect(Collectors.toCollection(TreeSet::new));
        Set<String> expected = new TreeSet<>(GraalModuleDetectionStrategy.PLATFORM);
        expected.addAll(List.of("ai", "billing", "code", "firewall", "iam", "meta", "notification", "support", "system", "tenant"));
        assertThat(names).isEqualTo(expected);
    }

    @Test
    @DisplayName("un contexte ne depend que de la plateforme, et la plateforme d'aucun contexte")
    void contextsOnlyDependOnThePlatform() {
        TreeSet<String> observed = new TreeSet<>();
        for (ApplicationModule module : modules) {
            String source = module.getIdentifier().toString();
            boolean platform = GraalModuleDetectionStrategy.PLATFORM.contains(source);
            module.getDirectDependencies(modules).stream()
                    .filter(d -> !d.getTargetModule().equals(module))
                    .filter(d -> !GraalModuleDetectionStrategy.PLATFORM.contains(d.getTargetModule().getIdentifier().toString()))
                    .map(d -> describe(source, platform, d))
                    .forEach(observed::add);
        }
        Ratchet.check("Dependances entre contextes", Path.of(DEPENDANCES_ECARTS), observed);
    }

    @Test
    @DisplayName("Spring Modulith ne releve aucun ecart nouveau (cycles, types internes)")
    void modulithFindsNoNewViolation() {
        List<String> observed = modules.detectViolations().getMessages().stream()
                .map(message -> LINE.matcher(message.replace('\n', ' ').strip()).replaceAll("($1)"))
                .distinct()
                .toList();
        Ratchet.check("Spring Modulith", Path.of(MODULITH_ECARTS), observed);
    }

    private static String describe(String source, boolean platform, ApplicationModuleDependency dependency) {
        return (platform ? "plateforme " : "contexte ") + source + " -> " + dependency.getTargetModule().getIdentifier()
                + " : " + dependency.getSourceType().getName() + " -> " + dependency.getTargetType().getName();
    }
}
