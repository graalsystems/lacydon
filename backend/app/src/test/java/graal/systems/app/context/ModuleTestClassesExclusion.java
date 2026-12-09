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
 * Le contexte complet ne voit pas les classes de TEST des anciens modules (C8, 2026-09-28).
 *
 * <p>Tant que chaque module etait un pom, ses classes de test n'etaient sur aucun autre classpath.
 * Fusionnees dans {@code app}, elles le sont toutes, et les balayages des modules
 * ({@code @ComponentScan(basePackageClasses = ...)}) les ramassent : le {@code RepositoryTestConfiguration}
 * de test de {@code graal.systems.tenant.jdbc} redefinissait {@code instantFactory}
 * ({@code BeanDefinitionOverrideException}), les {@code TestApplication} y auraient pose leur propre
 * {@code @SpringBootApplication}.</p>
 *
 * <p>Les 50 balayages excluent {@link TypeExcludeFilter}, qui ne fait rien tant qu'aucun delegue n'est
 * enregistre — donc rien en production. Ce listener, declare par le {@code spring.factories} de TEST
 * d'{@code app}, en enregistre un, et seulement pour une application dont la source est
 * {@link GraalApplication} : les tests de module gardent exactement le contexte qu'ils avaient (leurs
 * {@code TestApplication} et leurs configurations de test y restent visibles, certains en
 * dependent). Il couvre aussi les tests qui demarrent par {@code GraalApplication.main} ou
 * {@code GraalApplication.application().run}, hors du cadre de Spring Test.</p>
 *
 * <p>Est ecartee toute classe chargee depuis un repertoire {@code test-classes} et hors de
 * {@code graal.systems.app}.</p>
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
