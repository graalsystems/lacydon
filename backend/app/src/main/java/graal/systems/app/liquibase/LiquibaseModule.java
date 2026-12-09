package graal.systems.app.liquibase;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.app.modules.RuntimeCondition;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.jdbc.DataSourceBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;

import javax.sql.DataSource;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Module <strong>migrations</strong> : la DataSource JDBC dediee et le lanceur des neuf changelogs.
 *
 * <p>Voir {@link GraalMigrations} pour le « pourquoi ». Ici, seulement le cablage.</p>
 *
 * <h2>La DataSource</h2>
 * <p>Elle n'est utilisee que par Liquibase, au demarrage, puis fermee : le reste de l'application
 * est en R2DBC. On ne passe donc <strong>pas</strong> par {@code spring.datasource.*} et
 * {@code DataSourceAutoConfiguration}, qui poserait un pool Hikari permanent, des controles de
 * sante JDBC et un second dictionnaire de configuration pour la meme base. Un
 * {@code SimpleDriverDataSource} suffit et ne garde rien ouvert.</p>
 *
 * <h2>L'URL</h2>
 * <p>Par defaut elle est <strong>derivee de l'URL R2DBC</strong> : une seule URL a configurer, une
 * seule chance de se tromper. {@code GRAAL_JDBC_URL} la surcharge si besoin.</p>
 */
@Slf4j
@Configuration(proxyBeanMethods = false)
@RuntimeCondition(name = "graal.liquibase.enabled", matchIfMissing = true)
public class LiquibaseModule {

    @Value("${graal.liquibase.jdbc-url:}")
    private String jdbcUrl;

    @Value("${spring.r2dbc.url:}")
    private String r2dbcUrl;

    @Value("${spring.r2dbc.username:}")
    private String username;

    @Value("${spring.r2dbc.password:}")
    private String password;

    @Value("${graal.liquibase.contexts:graal}")
    private String contexts;

    // Chantier démarrage (2026-11-03) : ne pas relancer Liquibase quand cette base a déjà joué
    // exactement ces changelogs. Voir GraalMigrations#fingerprintApplies.
    @Value("${graal.liquibase.skip-when-unchanged:true}")
    private boolean skipWhenUnchanged;

    // Les quatre parametres que les changelogs du legacy citent en ${...}. Vides par defaut : le
    // contexte `graal` n'en a besoin d'aucun. Voir backend/ENV.md §4.1.
    @Value("${graal.liquibase.parameters.S3_ACCESS_KEY_ID:}")
    private String s3AccessKeyId;
    @Value("${graal.liquibase.parameters.S3_SECRET_ACCESS_KEY:}")
    private String s3SecretAccessKey;
    @Value("${graal.liquibase.parameters.GRAAL_SEED_USER_PASSWORD:}")
    private String seedUserPassword;
    @Value("${graal.liquibase.parameters.LOKI_PASSWORD:}")
    private String lokiPassword;

    @Bean
    public GraalMigrations graalMigrations() {
        return new GraalMigrations(migrationDataSource(), this.contexts, changeLogParameters(), this.skipWhenUnchanged);
    }

    private Map<String, String> changeLogParameters() {
        Map<String, String> parameters = new LinkedHashMap<>();
        put(parameters, "S3_ACCESS_KEY_ID", this.s3AccessKeyId);
        put(parameters, "S3_SECRET_ACCESS_KEY", this.s3SecretAccessKey);
        put(parameters, "GRAAL_SEED_USER_PASSWORD", this.seedUserPassword);
        put(parameters, "LOKI_PASSWORD", this.lokiPassword);
        return parameters;
    }

    private static void put(Map<String, String> parameters, String key, String value) {
        if (value != null && !value.isBlank()) {
            parameters.put(key, value);
        }
    }

    private DataSource migrationDataSource() {
        String url = jdbcUrl();
        log.info("Liquibase JDBC endpoint: {}", redact(url));
        SimpleDriverDataSource dataSource = DataSourceBuilder.create()
                .type(SimpleDriverDataSource.class)
                .url(url)
                .username(this.username)
                .password(this.password)
                .build();
        // Session en UTC, quel que soit le serveur ou la JVM (ADR 0031, étape 1) : les migrations de
        // dates (étape 2) en dépendront.
        return new org.springframework.jdbc.datasource.DelegatingDataSource(dataSource) {
            @Override
            public java.sql.Connection getConnection() throws java.sql.SQLException {
                return graal.systems.jdbc.SessionTimeZone.jdbc(super.getConnection());
            }

            @Override
            public java.sql.Connection getConnection(String username, String password) throws java.sql.SQLException {
                return graal.systems.jdbc.SessionTimeZone.jdbc(super.getConnection(username, password));
            }
        };
    }

    String jdbcUrl() {
        if (this.jdbcUrl != null && !this.jdbcUrl.isBlank()) {
            return this.jdbcUrl.trim();
        }
        return toJdbc(this.r2dbcUrl);
    }

    /**
     * Traduit une URL R2DBC en URL JDBC.
     *
     * <p>Les deux pilotes ne nomment pas le mode TLS de la meme facon : r2dbc-postgresql lit
     * {@code sslMode}, pgjdbc lit {@code sslmode}, tout en minuscules. Une base fournie par
     * l'operateur Zalando <strong>refuse toute connexion en clair</strong> (Spilo ecrit
     * {@code hostnossl all all all reject} dans {@code pg_hba.conf}) : se tromper de casse ici,
     * c'est un {@code pg_hba.conf rejects connection … no encryption} au demarrage.</p>
     */
    public static String toJdbc(String r2dbc) {
        if (r2dbc == null || r2dbc.isBlank()) {
            return "";
        }
        String url = r2dbc.trim();
        if (url.startsWith("jdbc:")) {
            return url;
        }
        if (url.startsWith("r2dbc:pool:")) {
            url = "r2dbc:" + url.substring("r2dbc:pool:".length());
        }
        if (!url.startsWith("r2dbc:")) {
            return url;
        }
        url = "jdbc:" + url.substring("r2dbc:".length());
        int query = url.indexOf('?');
        if (query < 0) {
            return url;
        }
        return url.substring(0, query) + "?" + url.substring(query + 1).replace("sslMode=", "sslmode=");
    }

    /** L'URL peut porter un mot de passe en clair dans sa chaine de requete. */
    static String redact(String url) {
        if (url == null) {
            return "";
        }
        return url.replaceAll("(?i)(password=)[^&]*", "$1***")
                .replaceAll("://[^/@]*:[^/@]*@", "://***:***@");
    }
}
