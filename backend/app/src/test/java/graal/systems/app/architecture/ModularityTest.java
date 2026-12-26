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
import com.tngtech.archunit.core.domain.JavaClass;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.modulith.core.ApplicationModule;
import org.springframework.modulith.core.ApplicationModuleDependency;
import org.springframework.modulith.core.ApplicationModules;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The boundaries between contexts, checked by <strong>Spring Modulith</strong> — to replace
 * the Maven boundary before the merge of the poms (C8). Workstream C7 of the 2026-09-27 review.
 *
 * <h2>The split</h2>
 * <p>{@code ApplicationModules.of("graal.systems")}, ignoring {@code graal.systems.app}: it is
 * the assembly, the only place where contexts meet (the bridges of
 * {@code graal.systems.app.bridge}). One module per direct sub-package; the platform is open,
 * a context only exposes its hexagonal API ({@link GraalModuleDetectionStrategy}).</p>
 *
 * <h2>Three rules</h2>
 * <ol>
 *   <li><strong>A context only depends on the platform</strong>, never on another context:
 *       a context that needs another goes through a bridge of {@code app}. It is the
 *       {@code allowedDependencies} that the review wanted, computed here without annotation.</li>
 *   <li><strong>The platform depends on no context.</strong></li>
 *   <li><strong>Modulith reports no new deviation</strong> ({@code detectViolations}: cycles,
 *       access to an internal type, field injection). Today's deviations are frozen in
 *       {@value #MODULITH_DISCREPANCIES} and can only go down ({@link Ratchet}).</li>
 * </ol>
 */
@Guard
class ModularityTest {

    static final String MODULITH_DISCREPANCIES = "src/test/resources/architecture/modulith-gaps.txt";
    static final String DEPENDENCY_DISCREPANCIES = "src/test/resources/architecture/dependencies-between-contexts.txt";

    /** Line numbers change at each edit of a file: they are removed from the deviations. */
    private static final Pattern LINE = Pattern.compile("\\((\\w+\\.java):\\d+\\)");

    private static ApplicationModules modules;

    @BeforeAll
    static void modules() {
        System.setProperty("spring.modulith.detection-strategy", GraalModuleDetectionStrategy.class.getName());
        // D3 (2026-09-30): graal.systems.mlflow (the old wrapper-mlflow, ignored here since C8) is
        // removed; the MLflow proxy lives in the system context (graal.systems.system.api.mlflow).
        modules = ApplicationModules.of("graal.systems", JavaClass.Predicates.resideInAPackage("graal.systems.app.."));
    }

    /**
     * The modules hold every class of graal-api with all it calls, some 300 MB. Spring Modulith also keeps them in a static
     * cache that it never empties: without this, they stay until the last guard of the JVM, which has 2 GB in CI.
     */
    @AfterAll
    static void releaseModules() {
        modules = null;
        ((Map<?, ?>) Objects.requireNonNull(ReflectionTestUtils.getField(ApplicationModules.class, "CACHE"))).clear();
    }

    @Test
    @DisplayName("the detected modules are the platform and the ten contexts (ai since ADR 0080), no more, no less")
    void theModulesAreThePlatformAndTheNineContexts() {
        Set<String> names = modules.stream().map(m -> m.getIdentifier().toString()).collect(Collectors.toCollection(TreeSet::new));
        Set<String> expected = new TreeSet<>(GraalModuleDetectionStrategy.PLATFORM);
        expected.addAll(List.of("ai", "billing", "code", "firewall", "iam", "meta", "notification", "support", "system", "tenant"));
        assertThat(names).isEqualTo(expected);
    }

    @Test
    @DisplayName("a context depends only on the platform, and the platform on no context")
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
        Ratchet.check("Dependencies between contexts", Path.of(DEPENDENCY_DISCREPANCIES), observed);
    }

    @Test
    @DisplayName("Spring Modulith reports no new violation (cycles, internal types)")
    void modulithFindsNoNewViolation() {
        List<String> observed = modules.detectViolations().getMessages().stream()
                .map(message -> LINE.matcher(message.replace('\n', ' ').strip()).replaceAll("($1)"))
                .distinct()
                .toList();
        Ratchet.check("Spring Modulith", Path.of(MODULITH_DISCREPANCIES), observed);
    }

    private static String describe(String source, boolean platform, ApplicationModuleDependency dependency) {
        return (platform ? "platform " : "context ") + source + " -> " + dependency.getTargetModule().getIdentifier()
                + ": " + dependency.getSourceType().getName() + " -> " + dependency.getTargetType().getName();
    }
}
