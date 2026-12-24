package graal.systems.app.nativeimage;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.springframework.aot.hint.MemberCategory;
import org.springframework.aot.hint.RuntimeHints;
import org.springframework.aot.hint.RuntimeHintsRegistrar;
import org.springframework.aot.hint.TypeReference;

import java.util.List;
import java.util.Set;

/**
 * The classes that Liquibase FILLS BY REFLECTION from the changelogs (changes, preconditions, SQL visitors):
 * public methods and constructors invocable in the native binary (ADR 0107 "Native").
 *
 * <p>Why not the tracing agent alone: Liquibase picks the setter BY NAME among {@code getMethods()}, whose
 * order is not guaranteed. On the JVM, the agent saw {@code PreconditionContainer.setOnFail(FailOption)}; the
 * binary of round 18 took {@code setOnFail(String)}, not registered, and died on its first new database
 * ({@code MissingReflectionRegistrationError}, 2026-11-07 — the binary of round 15 had landed on the right
 * overload). All the public overloads of the types of these packages are therefore declared, without depending
 * on an order.</p>
 */
public class LiquibaseReflectionHints implements RuntimeHintsRegistrar {

    static final List<String> PACKAGES = List.of("liquibase/change/", "liquibase/precondition/", "liquibase/sql/visitor/");

    @Override
    public void registerHints(RuntimeHints hints, ClassLoader classLoader) {
        for (String type : types(classLoader)) {
            hints.reflection().registerType(TypeReference.of(type),
                    MemberCategory.INVOKE_PUBLIC_CONSTRUCTORS, MemberCategory.INVOKE_PUBLIC_METHODS);
        }
    }

    static Set<String> types(ClassLoader classLoader) {
        return ClasspathTypes.in(classLoader, PACKAGES);
    }
}
