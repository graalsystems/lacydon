package graal.systems.app.architecture;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.app.Guard;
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
 * The <strong>hexagonal</strong> architecture of each context, checked by ArchUnit — what the
 * Maven modules {@code <context>/api}, {@code <context>/domain} and
 * {@code <context>/extensions/*} guaranteed by construction, and that the merge of the poms (C8)
 * will remove. Workstream C7 of the 2026-09-27 review.
 *
 * <h2>The three layers of a context, by package</h2>
 * <ul>
 *   <li><strong>API</strong> (the Maven module {@code api}): the context package (the model),
 *       {@code .adapter} (outbound ports), {@code .port} (inbound ports), {@code .json};</li>
 *   <li><strong>domain</strong>: {@code .domain..};</li>
 *   <li><strong>adapters</strong>: everything else — {@code .api..} (REST), {@code .jdbc},
 *       {@code .storage..}, {@code .keycloak}, {@code .scheduler..}, {@code .blob..}… An
 *       adapter is identified by the first segment that follows the context
 *       ({@code graal.systems.system.scheduler.k8s} -> {@code scheduler}), except
 *       {@code tenant.adapter.kubernetes}, an adapter filed under the ports package.</li>
 * </ul>
 *
 * <h2>The rules</h2>
 * <ol>
 *   <li>the domain depends on no adapter;</li>
 *   <li>the API (model and ports) depends neither on the domain nor on an adapter;</li>
 *   <li>an adapter does not depend on another adapter;</li>
 *   <li>no class under the old {@code fr.layer} prefix (successor of the antrun guard of C5,
 *       which only reads the sources).</li>
 * </ol>
 * <p>Today's deviations are frozen in {@value #GAPS} ({@link Ratchet}): the list can
 * only go down.</p>
 */
@Guard
class HexagonalArchitectureTest {

    static final String DISCREPANCIES = "src/test/resources/architecture/hexagonal-gaps.txt";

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
    @DisplayName("the imported classes cover the ten contexts (the test does not run empty)")
    void theImportIsNotEmpty() {
        for (String context : CONTEXTS) {
            assertThat(classes.stream().filter(c -> layer(c).filter(l -> l.startsWith(context + " ")).isPresent()).count())
                    .as("classes of context %s", context)
                    .isPositive();
        }
        assertThat(classes.stream().filter(c -> layer(c).filter(l -> l.endsWith(" domain")).isPresent()).count())
                .as("domain classes").isGreaterThan(50);
    }

    @Test
    @DisplayName("hexagon: domain -/-> adapter, API -/-> domain or adapter, adapter -/-> other adapter")
    void theHexagonHolds() {
        TreeSet<String> observed = new TreeSet<>();
        collect(observed, "R1 domain -> adapter", noClasses().that(inLayer("domain"))
                .should().dependOnClassesThat(inLayer("adapter"))
                .because("the domain only knows its ports"));
        collect(observed, "R2 API -> domain or adapter", noClasses().that(inLayer("api"))
                .should().dependOnClassesThat(inLayer("domain").or(inLayer("adapter")))
                .because("the model and the ports do not depend on what implements them"));
        collect(observed, "R3 adapter -> other adapter", classes().that(inLayer("adapter"))
                .should(notDependOnAnotherAdapter())
                .because("two adapters talk to each other through the domain ports"));
        collect(observed, "R4 package fr.layer", noClasses().should().resideInAPackage("fr.layer.."));
        Ratchet.check("Architecture hexagonale", Path.of(DISCREPANCIES), observed);
    }

    // --- layers ------------------------------------------------------------------------------

    /** {@code "<context> api|domain|adapter"} for a class of a context, empty otherwise. */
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
            return Optional.of(context + " domain");
        }
        return Optional.of(context + " adapter");
    }

    /** The adapter of a class: {@code system.scheduler}, {@code tenant.adapter.kubernetes}… */
    static String adapter(JavaClass type) {
        String[] segments = type.getPackageName().substring("graal.systems.".length()).split("\\.");
        if (segments.length >= 3 && segments[1].equals("adapter")) {
            return segments[0] + ".adapter." + segments[2];
        }
        return segments[0] + "." + segments[1];
    }

    private static DescribedPredicate<JavaClass> inLayer(String layer) {
        return new DescribedPredicate<>("in the " + layer + " layer of a context") {
            @Override
            public boolean test(JavaClass input) {
                return layer(input).filter(l -> l.endsWith(" " + layer)).isPresent();
            }
        };
    }

    /** Rule 3: a dependency on a class of ANOTHER adapter (same context or not). */
    private static ArchCondition<JavaClass> notDependOnAnotherAdapter() {
        return new ArchCondition<>("depend on no other adapter") {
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
