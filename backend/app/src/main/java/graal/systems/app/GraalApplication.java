package graal.systems.app;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.app.modules.CatalogModule;
import graal.systems.app.modules.EngagementModule;
import graal.systems.app.modules.IdentityModule;
import graal.systems.app.modules.IntelligenceModule;
import graal.systems.app.modules.PlatformCoreModule;
import graal.systems.app.modules.WorkloadsModule;
import graal.systems.app.nativeimage.NativeJavaHome;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.SpringApplication;
import org.springframework.context.annotation.FullyQualifiedAnnotationBeanNameGenerator;
import org.springframework.boot.actuate.autoconfigure.endpoint.jmx.JmxEndpointAutoConfiguration;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.admin.SpringApplicationAdminJmxAutoConfiguration;
import org.springframework.boot.autoconfigure.jmx.JmxAutoConfiguration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.freemarker.autoconfigure.FreeMarkerAutoConfiguration;
import org.springframework.boot.security.autoconfigure.SecurityAutoConfiguration;
import org.springframework.boot.security.autoconfigure.UserDetailsServiceAutoConfiguration;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.PropertySource;
import org.springframework.util.StringUtils;

import java.time.ZoneOffset;
import java.util.TimeZone;
import java.util.stream.Collectors;
import java.util.stream.StreamSupport;

/**
 * L'application unique de graal : {@code graal-api}.
 *
 * <p>Elle remplace les dix {@code Platform*Application} des anciens modules {@code <service>/server}.
 * Rien n'est decouvert : chaque configuration de chaque module est <strong>importee
 * explicitement</strong> par l'un des six {@code *Module} de {@code graal.systems.app.modules},
 * qui portent le tableau des drapeaux ({@code backend/FLAGS.md}).</p>
 *
 * <p><strong>Une seule replique.</strong> Le websocket, le watcher Kubernetes et le cron sont en
 * memoire : le chart deploie en {@code Recreate}, a une replique. Ne rien ecrire ici qui suppose
 * plusieurs repliques.</p>
 */
@Slf4j
@SpringBootApplication(
        // On ne balaie QUE le paquet de l'application : les beans des modules arrivent par les
        // @Import ci-dessous, jamais par un balayage large.
        scanBasePackages = "graal.systems.app",
        exclude = {
                FreeMarkerAutoConfiguration.class,
                SecurityAutoConfiguration.class,
                UserDetailsServiceAutoConfiguration.class,
                SpringApplicationAdminJmxAutoConfiguration.class,
                JmxAutoConfiguration.class,
                JmxEndpointAutoConfiguration.class
        })
@EnableConfigurationProperties
@Import({
        PlatformCoreModule.class,
        IdentityModule.class,
        WorkloadsModule.class,
        CatalogModule.class,
        EngagementModule.class,
        IntelligenceModule.class
})
public class GraalApplication {

    public static void main(String[] args) {
        // Les Instant sont lies a des colonnes `timestamp` SANS fuseau : relus dans une JVM qui n'est
        // pas en UTC, ils reviennent decales (2 h sur un poste en Europe/Paris, mesure le 2026-09-30).
        // Les pods de dev tournent en UTC, pas forcement une installation client : on l'impose ici,
        // que le chart pose -Duser.timezone ou non. La correction de fond (timestamptz) est une dette.
        TimeZone.setDefault(TimeZone.getTimeZone(ZoneOffset.UTC));
        NativeJavaHome.ensure();
        ConfigurableApplicationContext context = application().run(args);

        log.info("graal-api demarre avec les profils : {} (defaut : {})",
                StringUtils.arrayToDelimitedString(context.getEnvironment().getActiveProfiles(), ","),
                StringUtils.arrayToDelimitedString(context.getEnvironment().getDefaultProfiles(), ","));
        log.info("Sources de configuration : {}",
                StringUtils.collectionToDelimitedString(
                        StreamSupport.stream(context.getEnvironment().getPropertySources().spliterator(), true)
                                .map(PropertySource::getName).collect(Collectors.toList()), ","));
    }

    /**
     * L'application exactement telle que {@link #main} la lance. Separee de {@code main} pour une
     * seule raison : la matrice des drapeaux ({@code FeatureFlagsContractTest}, module {@code app})
     * demarre un contexte par drapeau et doit le faire avec CE reglage, pas une copie.
     */
    public static SpringApplication application() {
        SpringApplication springApplication = new SpringApplication(GraalApplication.class);
        // Les noms de beans deviennent des FQCN.
        //
        // Sans cela, le contexte unique ne demarre pas : neuf services declarent chacun une classe
        // nommee JacksonConfiguration, DomainConfiguration, RestApiConfig... Le generateur par
        // defaut de Spring nomme un composant balaye d'apres son nom SIMPLE decapitalise, donc
        // neuf beans "jacksonConfiguration" en conflit. Erreur exacte relevee au premier
        // demarrage : ConflictingBeanDefinitionException entre
        // graal.systems.billing.domain.JacksonConfiguration et graal.systems.meta.domain.JacksonConfiguration.
        //
        // Ce reglage ne touche QUE les composants balayes et les classes de configuration
        // importees. Les methodes @Bean gardent leur nom, ce qui est indispensable : WebFlux va
        // chercher `forwardedHeaderTransformer` par son nom.
        springApplication.setBeanNameGenerator(new FullyQualifiedAnnotationBeanNameGenerator());
        return springApplication;
    }
}
