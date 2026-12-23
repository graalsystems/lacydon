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
 * The flags DECIDED AT RUN TIME ({@link RuntimeFlag}) of the {@code *Module} (native workstream, ADR 0107):
 * their properties, their configurations, and the configurations imported WITHOUT a flag.
 *
 * <p>Who provides what is no longer derived from a per-package rule (lots 1 and 2): the S3 configurations of
 * four flags share one package, and a class imported by several flags belongs to no single one. It is
 * {@link RuntimeFlagIndex} that says it, according to the exact analysis of {@link
 * DisabledModulePorts#provided}.</p>
 */
public final class RuntimeFlags {

    private RuntimeFlags() {
    }

    /** A run-time flag: its properties (cascade included) and its configurations. */
    public record Flag(List<String> properties, List<Class<?>> configurations) {

        /** The property that names the flag (first of the cascade). */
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
                    // The inner classes of the module are also in this list: they are flag holders.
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

    /** The run-time flags of the {@code *Module}. */
    public static List<Flag> flags() {
        return FLAGS;
    }

    /** The flag that bears this name (its first property), or {@code null}. */
    public static Flag named(String name) {
        return FLAGS.stream().filter(f -> f.name().equals(name)).findFirst().orElse(null);
    }

    /** The configurations imported by the {@code *Module} WITHOUT a flag: what they provide is never removed. */
    public static List<Class<?>> alwaysConfigurations() {
        return ALWAYS;
    }

    /**
     * The property that switches this flag off in this environment, or {@code null} if it is on. Same rule as
     * {@code @ConditionalOnProperty(havingValue = "true", matchIfMissing = true)}, cascade included.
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
