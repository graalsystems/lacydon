package graal.systems.app.context;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.app.GraalApplication;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.SpringApplicationRunListener;
import org.springframework.boot.context.TypeExcludeFilter;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.type.classreading.MetadataReader;
import org.springframework.core.type.classreading.MetadataReaderFactory;

import java.io.IOException;

/**
 * The full context does not see the TEST classes of the old modules (C8, 2026-09-28).
 *
 * <p>As long as each module was a pom, its test classes were on no other classpath.
 * Merged into {@code app}, they all are, and the scans of the modules
 * ({@code @ComponentScan(basePackageClasses = ...)}) pick them up: the test {@code RepositoryTestConfiguration}
 * of {@code graal.systems.tenant.jdbc} redefined {@code instantFactory}
 * ({@code BeanDefinitionOverrideException}), the {@code TestApplication} classes would have added their own
 * {@code @SpringBootApplication}.</p>
 *
 * <p>The 50 scans exclude {@link TypeExcludeFilter}, which does nothing as long as no delegate is
 * registered — hence nothing in production. This listener, declared by the TEST {@code spring.factories}
 * of {@code app}, registers one, and only for an application whose source is
 * {@link GraalApplication}: the module tests keep exactly the context they had (their
 * {@code TestApplication} and their test configurations remain visible there, some
 * depend on them). It also covers the tests that start through {@code GraalApplication.main} or
 * {@code GraalApplication.application().run}, outside the Spring Test framework.</p>
 *
 * <p>Any class loaded from a {@code test-classes} directory and outside
 * {@code graal.systems.app} is excluded.</p>
 */
public class ModuleTestClassesExclusion implements SpringApplicationRunListener {

    private final boolean graalApplication;

    public ModuleTestClassesExclusion(SpringApplication application, String[] args) {
        this.graalApplication = application.getAllSources().contains(GraalApplication.class);
    }

    @Override
    public void contextPrepared(ConfigurableApplicationContext context) {
        if (graalApplication) {
            context.getBeanFactory().registerSingleton(Filter.class.getName(), new Filter());
        }
    }

    static final class Filter extends TypeExcludeFilter {

        @Override
        public boolean match(MetadataReader reader, MetadataReaderFactory factory) throws IOException {
            String className = reader.getClassMetadata().getClassName();
            return !className.startsWith("graal.systems.app.")
                    && reader.getResource().getURL().toString().contains("/test-classes/");
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof Filter;
        }

        @Override
        public int hashCode() {
            return Filter.class.hashCode();
        }
    }
}
