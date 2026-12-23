package graal.systems.app.architecture;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.springframework.modulith.core.ApplicationModuleDetectionStrategy;
import org.springframework.modulith.core.ApplicationModuleInformation;
import org.springframework.modulith.core.JavaPackage;
import org.springframework.modulith.core.NamedInterfaces;

import java.util.Set;
import java.util.stream.Stream;

/**
 * How Spring Modulith splits {@code graal.systems} — without a single annotation in production
 * code.
 *
 * <p>The modules are the direct sub-packages of {@code graal.systems} (Modulith's default
 * strategy). What changes is what each one EXPOSES:</p>
 * <ul>
 *   <li><strong>the platform</strong> ({@link #PLATFORM}) is <em>open</em>: all its types
 *       are public. It is the shared foundation ({@code core}, {@code rest}, RBAC…), made to be
 *       used by all contexts — the equivalent of {@code @ApplicationModule(type = OPEN)}
 *       that the review recommended, without {@code package-info} in nine Maven modules;</li>
 *   <li><strong>a context</strong> only exposes its hexagonal API: its base package (the
 *       model), {@code adapter} (outbound ports), {@code port} (inbound ports) and {@code json}.
 *       Its domain and its adapters ({@code domain}, {@code api} REST, {@code jdbc}…) are
 *       internal.</li>
 * </ul>
 *
 * <p>Plugged in through {@code spring.modulith.detection-strategy} (system property set by
 * {@link ModularityTest}), and therefore limited to tests.</p>
 */
public class GraalModuleDetectionStrategy implements ApplicationModuleDetectionStrategy {

    /** The shared foundation: open, and depends on no context. */
    static final Set<String> PLATFORM = Set.of(
            "core", "common", "rest", "security", "jdbc", "k8s", "netty", "network", "vault");

    /** What a context exposes: the shape of its {@code <context>/api} Maven modules. */
    static final Set<String> CONTEXT_API = Set.of("adapter", "port", "json");

    @Override
    public Stream<JavaPackage> getModuleBasePackages(JavaPackage basePackage) {
        return ApplicationModuleDetectionStrategy.directSubPackage().getModuleBasePackages(basePackage);
    }

    @Override
    public NamedInterfaces detectNamedInterfaces(JavaPackage basePackage, ApplicationModuleInformation information) {
        if (PLATFORM.contains(basePackage.getLocalName())) {
            return NamedInterfaces.forOpen(basePackage);
        }
        return NamedInterfaces.builder(basePackage).matching(CONTEXT_API).build();
    }
}
