package graal.systems.notification.jdbc;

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

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import com.ninja_squad.dbsetup.destination.DataSourceDestination;
import com.ninja_squad.dbsetup.destination.Destination;
import graal.systems.jdbc.r2dbc.R2dbcConfiguration;
import graal.systems.notification.ApiConfiguration;
import graal.systems.notification.json.CoreJacksonConfigurer;
import graal.systems.core.date.InstantFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.liquibase.autoconfigure.LiquibaseAutoConfiguration;
import org.springframework.boot.r2dbc.autoconfigure.R2dbcAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;
import org.springframework.test.context.TestPropertySource;

import javax.sql.DataSource;
import java.time.Instant;
import java.time.temporal.ChronoField;

@Configuration
@ComponentScan(basePackageClasses = RepositoryTestConfiguration.class)
@TestPropertySource(locations = "classpath:application.yml")
@ImportAutoConfiguration({
        R2dbcAutoConfiguration.class,
        R2dbcConfiguration.class,
        LiquibaseAutoConfiguration.class,
        ApiConfiguration.class
})
public class RepositoryTestConfiguration {

    @Bean
    public Destination destination(@Autowired DataSource dataSource) {
        return new DataSourceDestination(dataSource);
    }

    @Bean
    public InstantFactory instantFactory() {
        return () -> Instant.now().with(ChronoField.NANO_OF_SECOND, 0);
    }

    @Bean
    public ObjectMapper objectMapper() {
        JsonMapper.Builder builder = JsonMapper.builder();
        CoreJacksonConfigurer.configure(builder);
        return builder.build();
    }
}




