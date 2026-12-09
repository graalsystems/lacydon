package graal.systems.app.nativeimage;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import liquibase.change.core.CreateTableChange;
import liquibase.precondition.core.PreconditionContainer;
import org.junit.jupiter.api.Test;
import org.springframework.aot.hint.RuntimeHints;
import org.springframework.aot.hint.RuntimeHintsRegistrar;
import org.springframework.aot.hint.predicate.RuntimeHintsPredicates;
import org.springframework.core.io.support.SpringFactoriesLoader;

import java.lang.reflect.Method;
import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;

class LiquibaseReflectionHintsTest {

    private final RuntimeHints hints = new RuntimeHints();

    LiquibaseReflectionHintsTest() {
        new LiquibaseReflectionHints().registerHints(this.hints, getClass().getClassLoader());
    }

    @Test
    void everyOverloadOfAReflectiveSetterIsInvocable() {
        // Les DEUX surcharges : le binaire du tour 18 a pris celle que l'agent n'avait pas vue (2026-11-07).
        Method[] setOnFail = Arrays.stream(PreconditionContainer.class.getMethods())
                .filter(m -> m.getName().equals("setOnFail")).toArray(Method[]::new);
        assertThat(setOnFail).hasSizeGreaterThanOrEqualTo(2);
        for (Method m : setOnFail) {
            assertThat(RuntimeHintsPredicates.reflection().onMethodInvocation(m)).as(m.toString()).accepts(this.hints);
        }
        assertThat(RuntimeHintsPredicates.reflection().onType(CreateTableChange.class)).accepts(this.hints);
    }

    @Test
    void thePackagesAreReallyThere() {
        assertThat(LiquibaseReflectionHints.types(getClass().getClassLoader()))
                .anyMatch(t -> t.startsWith("liquibase.change.core."))
                .anyMatch(t -> t.startsWith("liquibase.precondition.core."))
                .anyMatch(t -> t.startsWith("liquibase.sql.visitor."));
    }

    @Test
    void theRegistrarIsTheOneTheAotLoads() {
        assertThat(SpringFactoriesLoader.forResourceLocation("META-INF/spring/aot.factories")
                .load(RuntimeHintsRegistrar.class))
                .anyMatch(LiquibaseReflectionHints.class::isInstance);
    }
}
