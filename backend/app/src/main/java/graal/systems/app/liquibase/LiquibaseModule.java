package graal.systems.app.liquibase;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.app.extension.ModuleRegistry;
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
 * <strong>Migrations</strong> module: the dedicated JDBC DataSource and the launcher of the nine changelogs.
 *
 * <p>See {@link GraalMigrations} for the "why". Here, only the wiring.</p>
 *
 * <h2>The DataSource</h2>
 * <p>It is only used by Liquibase, at startup, then closed: the rest of the application
 * is R2DBC. So we do <strong>not</strong> go through {@code spring.datasource.*} and
 * {@code DataSourceAutoConfiguration}, which would set up a permanent Hikari pool, JDBC health
 * checks and a second configuration dictionary for the same database. A
 * {@code SimpleDriverDataSource} is enough and keeps nothing open.</p>
 *
 * <h2>The URL</h2>
 * <p>By default it is <strong>derived from the R2DBC URL</strong>: a single URL to configure, a
 * single chance of getting it wrong. {@code GRAAL_JDBC_URL} overrides it if needed.</p>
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

    // Startup workstream (2026-11-03): do not rerun Liquibase when this database has already run
    // exactly these changelogs. See GraalMigrations#fingerprintApplies.
    @Value("${graal.liquibase.skip-when-unchanged:true}")
    private boolean skipWhenUnchanged;

    // The four parameters that the legacy changelogs cite as ${...}. Empty by default: the
    // `graal` context needs none of them. See backend/ENV.md §4.1.
    @Value("${graal.liquibase.parameters.S3_ACCESS_KEY_ID:}")
    private String s3AccessKeyId;
    @Value("${graal.liquibase.parameters.S3_SECRET_ACCESS_KEY:}")
    private String s3SecretAccessKey;
    @Value("${graal.liquibase.parameters.GRAAL_SEED_USER_PASSWORD:}")
    private String seedUserPassword;
    @Value("${graal.liquibase.parameters.LOKI_PASSWORD:}")
    private String lokiPassword;

    @Bean
    public GraalMigrations graalMigrations(ModuleRegistry modules) {
        return new GraalMigrations(migrationDataSource(), this.contexts, changeLogParameters(), this.skipWhenUnchanged,
                modules.migrations());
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
        // Session in UTC, whatever the server or the JVM (ADR 0031, step 1): the date
        // migrations (step 2) will depend on it.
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
     * Translates an R2DBC URL into a JDBC URL.
     *
     * <p>The two drivers do not name the TLS mode the same way: r2dbc-postgresql reads
     * {@code sslMode}, pgjdbc reads {@code sslmode}, all lowercase. A database provided by
     * the Zalando operator <strong>refuses every cleartext connection</strong> (Spilo writes
     * {@code hostnossl all all all reject} in {@code pg_hba.conf}): getting the case wrong here
     * means a {@code pg_hba.conf rejects connection … no encryption} at startup.</p>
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

    /** The URL may carry a cleartext password in its query string. */
    static String redact(String url) {
        if (url == null) {
            return "";
        }
        return url.replaceAll("(?i)(password=)[^&]*", "$1***")
                .replaceAll("://[^/@]*:[^/@]*@", "://***:***@");
    }
}
