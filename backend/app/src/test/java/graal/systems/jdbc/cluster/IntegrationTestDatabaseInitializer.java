package graal.systems.jdbc.cluster;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.MapPropertySource;

import java.util.Locale;
import java.util.Map;

/**
 * The database of the integration tests of the R2DBC repositories ({@code *IntegrationTest(s)}, profiles
 * {@code jdbc-<context>-test}): a NEW database per profile, provided by {@link ReplicaTestDatabase}.
 * That is Testcontainers on the workstation, and the PostgreSQL sidecar of the {@code graal-maven-verify} Task
 * in CI ({@code GRAAL_TEST_POSTGRES_URL}).
 *
 * <p>Before (debt 2 of {@code backend/CLAUDE.md}), these tests targeted {@code localhost:5432/master}
 * (user {@code sa}), a database that existed nowhere: they never ran
 * ({@code skip.integration.tests=true}), and that is what hid broken changelogs.</p>
 *
 * <p>Registered by {@code META-INF/spring.factories} of the test resources, it acts ONLY under a
 * {@code jdbc-*-test} profile: the other contexts (real context, guards) keep their database. The
 * database carries the name of the Liquibase schema and of the profile, so two profiles never share their
 * rows.</p>
 */
public class IntegrationTestDatabaseInitializer implements ApplicationContextInitializer<ConfigurableApplicationContext> {

    @Override
    public void initialize(ConfigurableApplicationContext context) {
        boolean repository = java.util.Arrays.stream(context.getEnvironment().getActiveProfiles())
                .anyMatch(p -> p.startsWith("jdbc-") && p.endsWith("-test"));
        if (!repository) {
            return;
        }
        String schema = context.getEnvironment().getProperty("spring.liquibase.default-schema", "public");
        String profile = String.join("_", context.getEnvironment().getActiveProfiles());
        String name = ("it_" + schema + "_" + profile).toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_]", "_");
        String changeLog = context.getEnvironment().getProperty("spring.liquibase.change-log");
        ReplicaTestDatabase database;
        try {
            database = ReplicaTestDatabase.create(name);
            // application.yml turns off Spring's Liquibase (the application migrates through GraalMigrations):
            // the profile's changelog is played here, in the `graal` seed context — that of
            // production. A broken changelog therefore fails these tests, which is their reason for being.
            if (changeLog != null && !changeLog.isBlank()) {
                database.migrate(schema, changeLog);
            }
        } catch (Exception e) {
            throw new IllegalStateException("cannot create integration test database '" + name + "'", e);
        }
        context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("integration-test-database", Map.of(
                "spring.r2dbc.url", database.r2dbcUrl,
                "spring.r2dbc.username", database.user,
                "spring.r2dbc.password", database.password)));
    }
}
