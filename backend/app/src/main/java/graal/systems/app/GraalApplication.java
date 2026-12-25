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
 * The single graal application: {@code graal-api}.
 *
 * <p>It replaces the ten {@code Platform*Application} of the former {@code <service>/server} modules.
 * Nothing is discovered: every configuration of every module is <strong>imported
 * explicitly</strong> by one of the six {@code *Module} of {@code graal.systems.app.modules},
 * which carry the flag table ({@code backend/FLAGS.md}).</p>
 *
 * <p><strong>Several replicas may run.</strong> The chart installs one by default (RollingUpdate,
 * {@code maxSurge: 0}). Whatever must be seen by all goes through PostgreSQL ({@code ReplicaBus}),
 * whatever must run once goes through {@code LeaderElection} or a row lock: keep nothing in memory
 * that another replica would need.</p>
 */
@Slf4j
@SpringBootApplication(
        // We scan ONLY the application package: the modules' beans come in through the
        // @Import below, never through a broad scan.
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
        // The Instants are bound to `timestamp` columns WITHOUT a time zone: read back in a JVM that is not
        // in UTC, they come back shifted (2 h on a Europe/Paris workstation, measured on 2026-09-30).
        // The dev pods run in UTC, a customer installation not necessarily: we impose it here,
        // whether the chart sets -Duser.timezone or not. The real fix (timestamptz) is a debt.
        TimeZone.setDefault(TimeZone.getTimeZone(ZoneOffset.UTC));
        NativeJavaHome.ensure();
        ConfigurableApplicationContext context = application().run(args);

        log.info("graal-api is starting with profiles: {} (default: {})",
                StringUtils.arrayToDelimitedString(context.getEnvironment().getActiveProfiles(), ","),
                StringUtils.arrayToDelimitedString(context.getEnvironment().getDefaultProfiles(), ","));
        log.info("Configuration sources: {}",
                StringUtils.collectionToDelimitedString(
                        StreamSupport.stream(context.getEnvironment().getPropertySources().spliterator(), true)
                                .map(PropertySource::getName).collect(Collectors.toList()), ","));
    }

    /**
     * The application exactly as {@link #main} launches it. Separated from {@code main} for a
     * single reason: the flag matrix ({@code FeatureFlagsContractTest}, module {@code app})
     * starts one context per flag and must do it with THIS setting, not a copy.
     */
    public static SpringApplication application() {
        SpringApplication springApplication = new SpringApplication(GraalApplication.class);
        // Bean names become FQCNs.
        //
        // Without this, the single context does not start: nine services each declare a class
        // named JacksonConfiguration, DomainConfiguration, RestApiConfig... Spring's default
        // generator names a scanned component after its decapitalized SIMPLE name, hence
        // nine conflicting "jacksonConfiguration" beans. Exact error recorded at the first
        // startup: ConflictingBeanDefinitionException between
        // graal.systems.billing.domain.JacksonConfiguration and graal.systems.meta.domain.JacksonConfiguration.
        //
        // This setting ONLY affects the scanned components and the imported configuration
        // classes. The @Bean methods keep their names, which is essential: WebFlux looks up
        // `forwardedHeaderTransformer` by its name.
        springApplication.setBeanNameGenerator(new FullyQualifiedAnnotationBeanNameGenerator());
        return springApplication;
    }
}
