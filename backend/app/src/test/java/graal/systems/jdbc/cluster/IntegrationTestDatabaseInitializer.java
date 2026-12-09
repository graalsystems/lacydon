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
 * La base des tests d'intégration des dépôts R2DBC ({@code *IntegrationTest(s)}, profils
 * {@code jdbc-<contexte>-test}) : une base NEUVE par profil, fournie par {@link ReplicaTestDatabase}.
 * C'est Testcontainers sur le poste, et le sidecar PostgreSQL de la Task {@code graal-maven-verify}
 * en CI ({@code GRAAL_TEST_POSTGRES_URL}).
 *
 * <p>Avant (dette 2 de {@code backend/CLAUDE.md}), ces tests visaient {@code localhost:5432/master}
 * (utilisateur {@code sa}), une base qui n'existait nulle part : ils ne tournaient jamais
 * ({@code skip.integration.tests=true}), et c'est ce qui a caché des changelogs cassés.</p>
 *
 * <p>Enregistré par {@code META-INF/spring.factories} des ressources de test, il n'agit QUE sous un
 * profil {@code jdbc-*-test} : les autres contextes (vrai contexte, gardes) gardent leur base. La
 * base porte le nom du schéma Liquibase et du profil, donc deux profils ne partagent jamais leurs
 * lignes.</p>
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
            // application.yml coupe le Liquibase de Spring (l'application migre par GraalMigrations) :
            // le changelog du profil est joué ici, dans le contexte de seed `graal` — celui de la
            // production. Un changelog cassé fait donc échouer ces tests, ce qui est leur raison d'être.
            if (changeLog != null && !changeLog.isBlank()) {
                database.migrate(schema, changeLog);
            }
        } catch (Exception e) {
            throw new IllegalStateException("base de test d'intégration « " + name + " » impossible à créer", e);
        }
        context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("integration-test-database", Map.of(
                "spring.r2dbc.url", database.r2dbcUrl,
                "spring.r2dbc.username", database.user,
                "spring.r2dbc.password", database.password)));
    }
}
