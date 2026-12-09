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
 * Les classes que Liquibase REMPLIT PAR RÉFLEXION depuis les changelogs (changements, préconditions, visiteurs SQL) :
 * méthodes et constructeurs publics invocables dans le binaire natif (ADR 0107 « Natif »).
 *
 * <p>Pourquoi pas l'agent de traçage seul : Liquibase choisit le setter PAR SON NOM parmi {@code getMethods()}, dont
 * l'ordre n'est pas garanti. Sur la JVM, l'agent a vu {@code PreconditionContainer.setOnFail(FailOption)} ; le binaire
 * du tour 18 a pris {@code setOnFail(String)}, non enregistrée, et mourait sur sa première base neuve
 * ({@code MissingReflectionRegistrationError}, 2026-11-07 — le binaire du tour 15 était tombé sur la bonne surcharge).
 * Toutes les surcharges publiques des types de ces paquets sont donc déclarées, sans dépendre d'un ordre.</p>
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
