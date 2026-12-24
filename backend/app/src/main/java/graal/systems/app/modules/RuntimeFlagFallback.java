package graal.systems.app.modules;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * A REPLACEMENT bean that only exists if this {@link RuntimeFlag} flag is off (native workstream, ADR 0107,
 * lot 3): the hand-written 501 stub of a "protocol" port ({@code DisabledModuleAdapters}). It replaces
 * {@code @ConditionalOnProperty(name = …, havingValue = "false")}, which Spring AOT would have frozen at build;
 * {@code RuntimeFlagGate} removes its definition at startup when the flag is on.
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.TYPE, ElementType.METHOD})
public @interface RuntimeFlagFallback {

    /** The flag name (its first property, the one that names it in {@code @RuntimeFlag}). */
    String value();
}
