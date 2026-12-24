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
 * A double of Boot's {@code SpringLiquibase}, with a guardrail: if {@code drop-first} is true
 * while a {@code dev}, {@code beta} or {@code prod} profile is active, the application stops
 * instead of purging the database.
 * <p>
 * S1: realigned with the Boot 4.1.1 API. Three differences from the Boot 2.6 version:
 * <ul>
 *   <li>{@code LiquibaseProperties.getContexts()} and {@code getLabelFilter()} now return
 *       {@code List<String>} and no longer {@code String}; {@code SpringLiquibase} still expects
 *       a comma-separated string;</li>
 *   <li>{@code setLabels(...)} became {@code setLabelFilter(...)};</li>
 *   <li>{@code LiquibaseAutoConfiguration.LiquibaseConfiguration} is package-private in
 *       Boot 4: it can no longer be named in {@code @AutoConfigureBefore}. Being placed before
 *       {@code LiquibaseAutoConfiguration} is enough, the inner class is part of it.</li>
 * </ul>
 * Deliberately not taken over, because the project configuration does not set them:
 * {@code showSummary}, {@code showSummaryOutput}, {@code uiService}, {@code analyticsEnabled},
 * {@code licenseKey} (Liquibase 4.27+/5.x options).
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
