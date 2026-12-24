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
 * A flag <strong>decided at run time</strong> (native workstream, ADR 0107, lot 1, 2026-11-04), put on an
 * inner class of a {@code *Module} IN PLACE OF {@code @ConditionalOnProperty}.
 *
 * <p><strong>Why.</strong> A property condition is evaluated when the context is built. On
 * the JVM, that is at pod startup: the chart decides. But Spring AOT — a prerequisite for a GraalVM
 * native image — builds the bean graph AT BUILD and engraves it: a configuration switched off by
 * {@code @ConditionalOnProperty} no longer exists in the binary, and the chart can no longer switch it back on
 * (measured on 2026-11-03: {@code EdgeAmqpConfiguration} absent from the generated code, ADR 0103). With
 * {@code @RuntimeFlag}, the configuration is ALWAYS imported — the graph is the same whatever the flag — and it
 * is {@code graal.systems.app.disabled.RuntimeFlagGate} that, at startup, neutralizes what it serves when the
 * flag is anything other than {@code true}.</p>
 *
 * <p><strong>Same semantics as the replaced condition</strong> ({@code havingValue = "true",
 * matchIfMissing = true}): absent = active; any value other than {@code true} (case ignored) switches off.
 * Several properties = cascade: ALL must be active (e.g. {@code system.rest-api} also requires
 * {@code system.common-rest-api}). The first one names the flag in {@code flags/flags.tsv}.</p>
 *
 * <p><strong>What the gate neutralizes today</strong>: routers ({@code RouterFunction}, lot 1), web
 * filters ({@code WebFilter}), routing tables ({@code HandlerMapping}) and ports exposed under their
 * interface (lot 2, 2026-11-05) — the contract fallback or {@code DisabledRoutes} then answers 501
 * {@code feature_disabled}, as when the configuration was absent. A flag whose configuration provides
 * something else (background task, error handler, event listener…) must NOT move to
 * {@code @RuntimeFlag} before the gate knows how to neutralize it: {@code RuntimeFlagCoverageTest} refuses
 * it.</p>
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.TYPE)
public @interface RuntimeFlag {

    /** The flag's property, then those it depends on in cascade. */
    String[] value();
}
