package graal.systems.app.disabled;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.app.modules.RuntimeFlag;
import org.springframework.context.annotation.Import;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.core.env.Environment;

import java.util.ArrayList;
import java.util.List;

/**
 * Les drapeaux DÉCIDÉS À L'EXÉCUTION ({@link RuntimeFlag}) des {@code *Module} (chantier natif, ADR 0107) : leurs
 * propriétés, leurs configurations, et les configurations importées SANS drapeau.
 *
 * <p>Qui fournit quoi n'est plus déduit d'une règle par paquet (lots 1 et 2) : les configurations S3 de quatre drapeaux
 * partagent un paquet, et une classe importée par plusieurs drapeaux n'appartient à aucun seul. C'est
 * {@link RuntimeFlagIndex} qui le dit, d'après l'analyse exacte de {@link DisabledModulePorts#provided}.</p>
 */
public final class RuntimeFlags {

    private RuntimeFlags() {
    }

    /** Un drapeau à l'exécution : ses propriétés (cascade comprise) et ses configurations. */
    public record Flag(List<String> properties, List<Class<?>> configurations) {

        /** La propriété qui nomme le drapeau (première de la cascade). */
        public String name() {
            return this.properties.get(0);
        }
    }

    private static final List<Flag> FLAGS;
    private static final List<Class<?>> ALWAYS;

    static {
        List<Flag> flags = new ArrayList<>();
        List<Class<?>> always = new ArrayList<>();
        for (Class<?> module : DisabledModulePorts.MODULES) {
            Import top = module.getAnnotation(Import.class);
            if (top != null) {
                for (Class<?> imported : top.value()) {
                    // Les classes internes du module sont aussi dans cette liste : ce sont des porteurs de drapeau.
                    if (imported.getEnclosingClass() != module) {
                        always.add(imported);
                    }
                }
            }
            for (Class<?> inner : module.getDeclaredClasses()) {
                Import imports = inner.getAnnotation(Import.class);
                if (imports == null) {
                    continue;
                }
                RuntimeFlag runtime = inner.getAnnotation(RuntimeFlag.class);
                if (runtime != null) {
                    flags.add(new Flag(List.of(runtime.value()), List.of(imports.value())));
                } else if (!AnnotatedElementUtils.hasAnnotation(inner, org.springframework.context.annotation.Conditional.class)) {
                    always.addAll(List.of(imports.value()));
                }
            }
        }
        FLAGS = List.copyOf(flags);
        ALWAYS = List.copyOf(always);
    }

    /** Les drapeaux à l'exécution des {@code *Module}. */
    public static List<Flag> flags() {
        return FLAGS;
    }

    /** Le drapeau qui porte ce nom (sa première propriété), ou {@code null}. */
    public static Flag named(String name) {
        return FLAGS.stream().filter(f -> f.name().equals(name)).findFirst().orElse(null);
    }

    /** Les configurations importées par les {@code *Module} SANS drapeau : ce qu'elles fournissent n'est jamais retiré. */
    public static List<Class<?>> alwaysConfigurations() {
        return ALWAYS;
    }

    /**
     * La propriété qui coupe ce drapeau dans cet environnement, ou {@code null} s'il est actif. Même règle que
     * {@code @ConditionalOnProperty(havingValue = "true", matchIfMissing = true)}, cascade comprise.
     */
    public static String disablingProperty(Flag flag, Environment environment) {
        for (String property : flag.properties()) {
            String value = environment.getProperty(property);
            if (value != null && !"true".equalsIgnoreCase(value)) {
                return property;
            }
        }
        return null;
    }
}
