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
import com.tngtech.archunit.base.DescribedPredicate;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.core.domain.Dependency;
import com.tngtech.archunit.lang.ArchCondition;
import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.lang.ConditionEvents;
import com.tngtech.archunit.lang.SimpleConditionEvent;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * L'architecture <strong>hexagonale</strong> de chaque contexte, verifiee par ArchUnit — ce que
 * les modules Maven {@code <contexte>/api}, {@code <contexte>/domain} et
 * {@code <contexte>/extensions/*} garantissaient par construction, et que la fusion des poms (C8)
 * va retirer. Chantier C7 de la revue du 2026-09-27.
 *
 * <h2>Les trois couches d'un contexte, par paquet</h2>
 * <ul>
 *   <li><strong>API</strong> (le module Maven {@code api}) : le paquet du contexte (le modele),
 *       {@code .adapter} (ports sortants), {@code .port} (ports entrants), {@code .json} ;</li>
 *   <li><strong>domaine</strong> : {@code .domain..} ;</li>
 *   <li><strong>adaptateurs</strong> : tout le reste — {@code .api..} (REST), {@code .jdbc},
 *       {@code .storage..}, {@code .keycloak}, {@code .scheduler..}, {@code .blob..}… Un
 *       adaptateur est identifie par le premier segment qui suit le contexte
 *       ({@code graal.systems.system.scheduler.k8s} -> {@code scheduler}), sauf
 *       {@code tenant.adapter.kubernetes}, adaptateur range sous le paquet des ports.</li>
 * </ul>
 *
 * <h2>Les regles</h2>
 * <ol>
 *   <li>le domaine ne depend d'aucun adaptateur ;</li>
 *   <li>l'API (modele et ports) ne depend ni du domaine ni d'un adaptateur ;</li>
 *   <li>un adaptateur ne depend pas d'un autre adaptateur ;</li>
 *   <li>aucune classe sous l'ancien prefixe {@code fr.layer} (successeur de la garde antrun du C5,
 *       qui ne lit que les sources).</li>
 * </ol>
 * <p>Les ecarts d'aujourd'hui sont figes dans {@value #ECARTS} ({@link Ratchet}) : la liste ne
 * peut que baisser.</p>
 */
@Garde
class HexagonalArchitectureTest {

    static final String ECARTS = "src/test/resources/architecture/hexagonal-ecarts.txt";

    static final Set<String> CONTEXTS = Set.of(
            "ai", "billing", "code", "firewall", "iam", "meta", "notification", "support", "system", "tenant");

    private static final Set<String> API_PACKAGES = Set.of("adapter", "port", "json");
    private static final Pattern LINE = Pattern.compile("\\((\\w+\\.java):\\d+\\)");

    private static JavaClasses classes;

    @BeforeAll
    static void importClasses() {
        classes = new ClassFileImporter()
                .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
                .importPackages("graal.systems", "fr.layer");
    }

    @Test
    @DisplayName("les classes importees couvrent les dix contextes (le test ne tourne pas a vide)")
    void theImportIsNotEmpty() {
        for (String context : CONTEXTS) {
            assertThat(classes.stream().filter(c -> layer(c).filter(l -> l.startsWith(context + " ")).isPresent()).count())
                    .as("classes du contexte %s", context)
                    .isPositive();
        }
        assertThat(classes.stream().filter(c -> layer(c).filter(l -> l.endsWith(" domaine")).isPresent()).count())
                .as("classes de domaine").isGreaterThan(50);
    }

    @Test
    @DisplayName("hexagone : domaine -/-> adaptateur, API -/-> domaine ni adaptateur, adaptateur -/-> autre adaptateur")
    void theHexagonHolds() {
        TreeSet<String> observed = new TreeSet<>();
        collect(observed, "R1 domaine -> adaptateur", noClasses().that(inLayer("domaine"))
                .should().dependOnClassesThat(inLayer("adaptateur"))
                .because("le domaine ne connait que ses ports"));
        collect(observed, "R2 API -> domaine ou adaptateur", noClasses().that(inLayer("api"))
                .should().dependOnClassesThat(inLayer("domaine").or(inLayer("adaptateur")))
                .because("le modele et les ports ne dependent pas de ce qui les implemente"));
        collect(observed, "R3 adaptateur -> autre adaptateur", classes().that(inLayer("adaptateur"))
                .should(notDependOnAnotherAdapter())
                .because("deux adaptateurs se parlent par les ports du domaine"));
        collect(observed, "R4 paquet fr.layer", noClasses().should().resideInAPackage("fr.layer.."));
        Ratchet.check("Architecture hexagonale", Path.of(ECARTS), observed);
    }

    // --- couches -----------------------------------------------------------------------------

    /** {@code "<contexte> api|domaine|adaptateur"} pour une classe d'un contexte, vide sinon. */
    static Optional<String> layer(JavaClass type) {
        String name = type.getPackageName();
        if (!name.startsWith("graal.systems.")) {
            return Optional.empty();
        }
        String[] segments = name.substring("graal.systems.".length()).split("\\.");
        if (!CONTEXTS.contains(segments[0])) {
            return Optional.empty();
        }
        String context = segments[0];
        if (segments.length == 1 || (segments.length == 2 && API_PACKAGES.contains(segments[1]))) {
            return Optional.of(context + " api");
        }
        if (segments[1].equals("domain")) {
            return Optional.of(context + " domaine");
        }
        return Optional.of(context + " adaptateur");
    }

    /** L'adaptateur d'une classe : {@code system.scheduler}, {@code tenant.adapter.kubernetes}… */
    static String adapter(JavaClass type) {
        String[] segments = type.getPackageName().substring("graal.systems.".length()).split("\\.");
        if (segments.length >= 3 && segments[1].equals("adapter")) {
            return segments[0] + ".adapter." + segments[2];
        }
        return segments[0] + "." + segments[1];
    }

    private static DescribedPredicate<JavaClass> inLayer(String layer) {
        return new DescribedPredicate<>("dans la couche " + layer + " d'un contexte") {
            @Override
            public boolean test(JavaClass input) {
                return layer(input).filter(l -> l.endsWith(" " + layer)).isPresent();
            }
        };
    }

    /** Regle 3 : une dependance vers une classe d'un AUTRE adaptateur (meme contexte ou non). */
    private static ArchCondition<JavaClass> notDependOnAnotherAdapter() {
        return new ArchCondition<>("ne dependre d'aucun autre adaptateur") {
            @Override
            public void check(JavaClass item, ConditionEvents events) {
                String own = adapter(item);
                for (Dependency dependency : item.getDirectDependenciesFromSelf()) {
                    JavaClass target = dependency.getTargetClass();
                    if (layer(target).filter(l -> l.endsWith(" adaptateur")).isPresent() && !adapter(target).equals(own)) {
                        events.add(SimpleConditionEvent.violated(dependency, dependency.getDescription()));
                    }
                }
            }
        };
    }

    private static void collect(TreeSet<String> observed, String rule, ArchRule archRule) {
        List<String> details = archRule.allowEmptyShould(true).evaluate(classes).getFailureReport().getDetails();
        for (String detail : details) {
            observed.add("[" + rule + "] " + LINE.matcher(detail.replace('\n', ' ').strip()).replaceAll("($1)"));
        }
    }
}
