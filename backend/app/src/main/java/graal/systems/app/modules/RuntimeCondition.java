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
 * A condition on a property <strong>decided at startup</strong> (native workstream, ADR 0107, lot 5), in place
 * of {@code @ConditionalOnProperty} outside the {@code *Module}: the bean (or the configuration, and everything
 * it declares) stays in the graph that Spring AOT engraves at build, and
 * {@code graal.systems.app.disabled.RuntimeFlagGate} removes its definition at startup if the condition is false
 * — before any instantiation, with the same result as the old condition.
 *
 * <p>Same rule as {@code @ConditionalOnProperty(name, havingValue, matchIfMissing)} (case-insensitive
 * comparison). With {@link #nonBlank()}, the condition is "property present, non-empty, and not Infisical's
 * {@code <no value>} sentinel" — which no Spring property condition can express (an environment variable that is
 * PRESENT and empty beats the default).</p>
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.TYPE, ElementType.METHOD})
public @interface RuntimeCondition {

    /** The property read. */
    String name();

    /** The expected value (case-insensitive). Ignored with {@link #nonBlank()}. */
    String havingValue() default "true";

    /** True if the property is absent. */
    boolean matchIfMissing() default false;

    /** The condition is "present and non-empty", whatever the value. */
    boolean nonBlank() default false;
}
