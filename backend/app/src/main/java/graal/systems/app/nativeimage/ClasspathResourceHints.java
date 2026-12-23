package graal.systems.app.nativeimage;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.springframework.aot.hint.RuntimeHints;
import org.springframework.aot.hint.RuntimeHintsRegistrar;

import java.util.List;

/**
 * The classpath resources that graal-api reads at run time, declared for the native image (native workstream,
 * ADR 0107 "Native"). {@code native-image} only embeds declared resources: without these patterns, the binary
 * started and stopped on "merged.yaml absent du classpath" (2026-11-06). On the JVM, these hints change nothing.
 *
 * <p>Registered by {@code META-INF/spring/aot.factories}, not by {@code @ImportRuntimeHints}: no bean definition
 * is added. A new resource, read by {@code getResource*}, {@code ClassPathResource} or {@code classpath:},
 * is added here; {@code ClasspathResourceHintsTest} checks that each pattern designates at least one real
 * resource.</p>
 */
public class ClasspathResourceHints implements RuntimeHintsRegistrar {

    /** Patterns in the format of {@code ResourceHints#registerPattern}, relative to the classpath root. */
    static final List<String> PATTERNS = List.of(
            // The contract (protocol module): ContractOperations, ApiDocContract, AgentPolicyWebFilter…
            "merged.yaml",
            "*-v100.yaml",
            // Imported by spring.config.import: Boot only declares application*.
            "graal-defaults.yml",
            // The ten changelogs and their seed CSVs (GraalMigrations).
            "db/**",
            // FreeMarker templates of runs and e-mails, scripts included as is.
            "templates/**",
            // Shipped low-code gallery (EtlTemplateCatalog), assistants guide, workspace core.
            "lowcode/**",
            "ai/**",
            "kernel/**",
            // PDF invoice fonts, /docs page, support domain lists.
            "fonts/**",
            "api-docs/**",
            "domain-*.json",
            // The flag index written at the AOT build (RuntimeFlagIndex).
            "META-INF/graal/**",
            // Swagger UI served by /docs (webjar).
            "META-INF/resources/webjars/swagger-ui/**");

    @Override
    public void registerHints(RuntimeHints hints, ClassLoader classLoader) {
        PATTERNS.forEach(pattern -> hints.resources().registerPattern(pattern));
    }
}
