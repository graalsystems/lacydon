package graal.systems.app;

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

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The registry of the BLOCKING guards of the {@code app} module (C7). It is itself a guard: it
 * runs in the {@code guards} execution and fails if one of the classes below loses
 * {@link Guard} — it would silently fall back into the default execution, where red tests are
 * still tolerated (C9). Removing a guard from this list is a choice to be made in review, not a
 * side effect.
 */
@Guard
class GuardRegistryTest {

    /** By their name: the test classes are package-private. */
    static final List<String> GUARDS = List.of(
            "graal.systems.app.architecture.ModularityTest",
            "graal.systems.app.architecture.HexagonalArchitectureTest",
            "graal.systems.app.context.GraalApplicationContextTest",
            "graal.systems.app.context.OpenApiContractCoverageTest",
            "graal.systems.app.context.FeatureFlagsContractTest");

    @Test
    @DisplayName("the five C7 guards carry @Guard, so they run in the blocking execution")
    void everyGuardIsTagged() {
        assertThat(GUARDS).allSatisfy(name -> {
            Class<?> guard;
            try {
                guard = Class.forName(name);
            } catch (ClassNotFoundException e) {
                throw new AssertionError("guard not found: " + name, e);
            }
            assertThat(guard.isAnnotationPresent(Guard.class)).as(name).isTrue();
        });
    }
}
