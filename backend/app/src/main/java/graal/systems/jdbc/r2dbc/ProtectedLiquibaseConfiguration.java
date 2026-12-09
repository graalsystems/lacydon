package graal.systems.jdbc.r2dbc;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import liquibase.change.DatabaseChange;
import liquibase.integration.spring.SpringLiquibase;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfigureBefore;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.jdbc.DataSourceBuilder;
import org.springframework.boot.liquibase.autoconfigure.DataSourceClosingSpringLiquibase;
import org.springframework.boot.liquibase.autoconfigure.LiquibaseAutoConfiguration;
import org.springframework.boot.liquibase.autoconfigure.LiquibaseDataSource;
import org.springframework.boot.liquibase.autoconfigure.LiquibaseProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;
import org.springframework.util.Assert;
import org.springframework.util.CollectionUtils;
import org.springframework.util.StringUtils;

import javax.sql.DataSource;
import java.util.List;

/**
 * Double du {@code SpringLiquibase} de Boot, avec un garde-fou : si {@code drop-first} est vrai
 * alors qu'un profil {@code dev}, {@code beta} ou {@code prod} est actif, l'application s'arrête
 * au lieu de purger la base.
 * <p>
 * S1 : recalé sur l'API Boot 4.1.1. Trois écarts avec la version Boot 2.6 :
 * <ul>
 *   <li>{@code LiquibaseProperties.getContexts()} et {@code getLabelFilter()} renvoient maintenant
 *       des {@code List<String>} et non plus des {@code String} ; {@code SpringLiquibase} attend
 *       toujours une chaîne séparée par des virgules ;</li>
 *   <li>{@code setLabels(...)} est devenu {@code setLabelFilter(...)} ;</li>
 *   <li>{@code LiquibaseAutoConfiguration.LiquibaseConfiguration} est de visibilité paquet en
 *       Boot 4 : on ne peut plus la citer dans {@code @AutoConfigureBefore}. Se placer avant
 *       {@code LiquibaseAutoConfiguration} suffit, la classe interne en fait partie.</li>
 * </ul>
 * Non repris volontairement, parce que la configuration du projet ne les pose pas :
 * {@code showSummary}, {@code showSummaryOutput}, {@code uiService}, {@code analyticsEnabled},
 * {@code licenseKey} (options Liquibase 4.27+/5.x).
 */
@Slf4j
@Configuration(proxyBeanMethods = false)
@ConditionalOnClass({SpringLiquibase.class, DatabaseChange.class})
@ConditionalOnProperty(prefix = "spring.liquibase.ensure", name = "enabled", matchIfMissing = false)
@AutoConfigureBefore(LiquibaseAutoConfiguration.class)
@EnableConfigurationProperties(LiquibaseProperties.class)
@RequiredArgsConstructor
public
class ProtectedLiquibaseConfiguration {

    private final LiquibaseProperties properties;
    private final Environment environment;

    @Bean
    public SpringLiquibase liquibase(ObjectProvider<DataSource> dataSource,
                                     @LiquibaseDataSource ObjectProvider<DataSource> liquibaseDataSource) {

        log.info("Protecting Liquibase behavior... ");
        if (this.properties.isDropFirst()) {
            List<String> activeProfiles = List.of(this.environment.getActiveProfiles());
            if (activeProfiles.contains("dev")
                    || activeProfiles.contains("beta")
                    || activeProfiles.contains("prod")) {
                log.error("LIQUIBASE IS CONFIGURED TO DELETE THE DATA ON A NON-LOCAL ENVIRONMENT. CRASHING THE APPLICATION NOW...");
                System.exit(-1);
            }
            log.warn("Dropping the data first with liquibase, because using active profiles {}", activeProfiles);
        }

        SpringLiquibase liquibase = createSpringLiquibase(liquibaseDataSource.getIfAvailable(),
                dataSource.getIfUnique());
        liquibase.setChangeLog(this.properties.getChangeLog());
        liquibase.setClearCheckSums(this.properties.isClearChecksums());
        if (!CollectionUtils.isEmpty(this.properties.getContexts())) {
            liquibase.setContexts(StringUtils.collectionToCommaDelimitedString(this.properties.getContexts()));
        }
        liquibase.setDefaultSchema(this.properties.getDefaultSchema());
        liquibase.setLiquibaseSchema(this.properties.getLiquibaseSchema());
        liquibase.setLiquibaseTablespace(this.properties.getLiquibaseTablespace());
        liquibase.setDatabaseChangeLogTable(this.properties.getDatabaseChangeLogTable());
        liquibase.setDatabaseChangeLogLockTable(this.properties.getDatabaseChangeLogLockTable());
        liquibase.setDropFirst(this.properties.isDropFirst());
        liquibase.setShouldRun(this.properties.isEnabled());
        if (!CollectionUtils.isEmpty(this.properties.getLabelFilter())) {
            liquibase.setLabelFilter(StringUtils.collectionToCommaDelimitedString(this.properties.getLabelFilter()));
        }
        liquibase.setChangeLogParameters(this.properties.getParameters());
        liquibase.setRollbackFile(this.properties.getRollbackFile());
        liquibase.setTestRollbackOnUpdate(this.properties.isTestRollbackOnUpdate());
        liquibase.setTag(this.properties.getTag());
        return liquibase;
    }

    private SpringLiquibase createSpringLiquibase(DataSource liquibaseDataSource, DataSource dataSource) {
        LiquibaseProperties properties = this.properties;
        DataSource migrationDataSource = getMigrationDataSource(liquibaseDataSource, dataSource, properties);
        SpringLiquibase liquibase = (migrationDataSource == liquibaseDataSource
                || migrationDataSource == dataSource) ? new SpringLiquibase()
                : new DataSourceClosingSpringLiquibase();
        liquibase.setDataSource(migrationDataSource);
        return liquibase;
    }

    private DataSource getMigrationDataSource(DataSource liquibaseDataSource, DataSource dataSource,
                                              LiquibaseProperties properties) {
        if (liquibaseDataSource != null) {
            return liquibaseDataSource;
        }
        if (properties.getUrl() != null) {
            DataSourceBuilder<?> builder = DataSourceBuilder.create().type(SimpleDriverDataSource.class);
            builder.url(properties.getUrl());
            applyCommonBuilderProperties(properties, builder);
            return builder.build();
        }
        if (properties.getUser() != null && dataSource != null) {
            DataSourceBuilder<?> builder = DataSourceBuilder.derivedFrom(dataSource)
                    .type(SimpleDriverDataSource.class);
            applyCommonBuilderProperties(properties, builder);
            return builder.build();
        }
        Assert.state(dataSource != null, "Liquibase migration DataSource missing");
        return dataSource;
    }

    private void applyCommonBuilderProperties(LiquibaseProperties properties, DataSourceBuilder<?> builder) {
        builder.username(properties.getUser());
        builder.password(properties.getPassword());
        if (StringUtils.hasText(properties.getDriverClassName())) {
            builder.driverClassName(properties.getDriverClassName());
        }
    }


}
