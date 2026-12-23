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

import io.r2dbc.spi.ConnectionFactory;
import lombok.RequiredArgsConstructor;
import org.postgresql.ds.PGSimpleDataSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.r2dbc.autoconfigure.R2dbcProperties;
import org.springframework.boot.jdbc.DataSourceBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.convert.converter.Converter;
import org.springframework.data.r2dbc.config.AbstractR2dbcConfiguration;
import org.springframework.data.r2dbc.convert.R2dbcCustomConversions;
import org.springframework.transaction.ReactiveTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.util.StringUtils;

import javax.sql.DataSource;
import java.util.ArrayList;
import java.util.List;

@Configuration
@EnableTransactionManagement
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class R2dbcConfiguration extends AbstractR2dbcConfiguration {

    private final R2dbcProperties properties;

    /**
     * S1: {@code ConnectionFactoryBuilder.of(R2dbcProperties, Supplier)} no longer exists in Boot 4;
     * the assembly from properties moved into a package-private class
     * ({@code ConnectionFactoryOptionsInitializer}). So we start again from the URL, which is the only
     * setting actually used by the project's {@code platform-*.yml}, adding to it
     * the user name and password (the latter comes from Infisical, {@code POSTGRES_PASSWORD}).
     */
    @org.springframework.beans.factory.annotation.Value("${graal.db.statement-timeout:30s}")
    private String statementTimeout = "30s";

    @org.springframework.beans.factory.annotation.Value("${graal.db.lock-timeout:5s}")
    private String lockTimeout = "5s";

    /**
     * A REAL pool (2026-10-03). Until then, this method returned the bare factory of the URL
     * ({@code r2dbc:postgresql://…}): NO pool — one connection (TLS included against Spilo) per
     * operation, without a ceiling — and, Boot's autoconfiguration being bypassed by this bean,
     * {@code spring.r2dbc.pool.*} as well as the {@code ConnectionFactoryOptionsBuilderCustomizer}s were
     * silently ignored. Now:
     * <ul>
     *   <li>{@code ConnectionPool} configured by {@code spring.r2dbc.pool.*} (acquisition timeout: 503 beyond
     *   it);</li>
     *   <li>session startup options: {@code TimeZone=UTC} (ADR 0031), {@code statement_timeout}
     *       and {@code lock_timeout} ({@code graal.db.*}) — a query blocked by a lock fails instead
     *       of waiting without limit while holding its connection.</li>
     * </ul>
     */
    // EXACT (covariant) return type: Spring AOT puts the reflection hint of the destroy
    // method on the DECLARED type of the bean. Declared as `ConnectionFactory`, the native binary did not find
    // `dispose` and refused to start ("Could not find a destroy method named 'dispose'",
    // 2026-11-06, ADR 0107 "Native").
    @Bean(destroyMethod = "dispose")
    @Override
    public io.r2dbc.pool.ConnectionPool connectionFactory() {
        String url = this.properties.getUrl().replace("r2dbc:pool:", "r2dbc:");
        io.r2dbc.spi.ConnectionFactoryOptions.Builder options = io.r2dbc.spi.ConnectionFactoryOptions.parse(url).mutate();
        if (StringUtils.hasText(this.properties.getUsername())) {
            options.option(io.r2dbc.spi.ConnectionFactoryOptions.USER, this.properties.getUsername());
        }
        if (this.properties.getPassword() != null) {
            options.option(io.r2dbc.spi.ConnectionFactoryOptions.PASSWORD, this.properties.getPassword());
        }
        options.option(io.r2dbc.postgresql.PostgresqlConnectionFactoryProvider.OPTIONS, sessionOptions(this.statementTimeout, this.lockTimeout));
        ConnectionFactory connections = io.r2dbc.spi.ConnectionFactories.get(options.build());

        var pool = this.properties.getPool();
        io.r2dbc.pool.ConnectionPoolConfiguration.Builder configuration = io.r2dbc.pool.ConnectionPoolConfiguration.builder(connections)
                .name("graal-api")
                .initialSize(pool.getInitialSize())
                .maxSize(pool.getMaxSize())
                .minIdle(pool.getMinIdle())
                .acquireRetry(pool.getAcquireRetry())
                .maxIdleTime(pool.getMaxIdleTime())
                .validationDepth(pool.getValidationDepth());
        if (pool.getMaxLifeTime() != null) {
            configuration.maxLifeTime(pool.getMaxLifeTime());
        }
        if (pool.getMaxAcquireTime() != null) {
            configuration.maxAcquireTime(pool.getMaxAcquireTime());
        }
        if (pool.getMaxCreateConnectionTime() != null) {
            configuration.maxCreateConnectionTime(pool.getMaxCreateConnectionTime());
        }
        if (pool.getMaxValidationTime() != null) {
            configuration.maxValidationTime(pool.getMaxValidationTime());
        }
        if (StringUtils.hasText(pool.getValidationQuery())) {
            configuration.validationQuery(pool.getValidationQuery());
        }
        // Defense in depth (2026-10-15): a connection neither leaves nor returns to the pool inside a
        // transaction. The known cause is closed by CancelSafeR2dbcTransactionManager; this catches
        // any other leak instead of poisoning the following queries (25P02).
        configuration.postAllocate(connection -> endLeakedTransaction(connection, "on leaving the pool"));
        configuration.preRelease(connection -> endLeakedTransaction(connection, "on return to the pool"));
        return new io.r2dbc.pool.ConnectionPool(configuration.build());
    }

    /**
     * Ends ({@code ROLLBACK}) a transaction that a connection still carries when entering or leaving the
     * pool, with a WARN: it is a defect of the previous caller (2026-10-15, `fix/connexion-transaction-avortee`).
     *
     * <p>Without this, the leaking transaction was passed to the next borrower: its statements ran
     * inside it (never committed in auto-commit, refused in read-only), and as soon as one of them
     * failed, every request served by the connection fell into {@code 25P02 current transaction is
     * aborted} from its first statement. {@code PooledConnection} only catches up transactions
     * opened by ITS {@code beginTransaction} and released by ITS {@code close} — not a connection returned
     * to the pool by the cancellation of an acquisition (see {@link CancelSafeR2dbcTransactionManager}).</p>
     *
     * <p>The state is that of the last {@code ReadyForQuery} received by the driver: no round trip to the
     * database for a healthy connection.</p>
     */
    static org.reactivestreams.Publisher<Void> endLeakedTransaction(io.r2dbc.spi.Connection connection, String moment) {
        if (connection.isAutoCommit()) {
            return reactor.core.publisher.Mono.empty();
        }
        org.slf4j.LoggerFactory.getLogger(R2dbcConfiguration.class)
                .warn("R2DBC connection in a transaction {}: ROLLBACK (a transaction leaked from the previous request)", moment);
        return connection.rollbackTransaction();
    }

    /** The startup parameters of a graal-api R2DBC session. */
    static java.util.Map<String, String> sessionOptions(String statementTimeout, String lockTimeout) {
        java.util.Map<String, String> options = new java.util.LinkedHashMap<>(graal.systems.jdbc.SessionTimeZone.R2DBC_OPTIONS);
        options.put("statement_timeout", statementTimeout);
        options.put("lock_timeout", lockTimeout);
        return java.util.Map.copyOf(options);
    }

    @Configuration
    @ConditionalOnProperty(prefix = "spring.r2dbc", name = "type", havingValue = "postgresql")
    @RequiredArgsConstructor(onConstructor = @__(@Autowired))
    static class PostgresR2dbcConfiguration {

        private final R2dbcProperties properties;

        @Bean
        public DataSource dataSource() {
            return DataSourceBuilder.create()
                    .driverClassName("org.postgresql.Driver")
                    .url(this.properties.getUrl()
                            .replace("r2dbc:postgresql:failover", "jdbc:postgresql")
                            .replace("r2dbc:postgresql", "jdbc:postgresql")
                    )
                    .username(this.properties.getUsername())
                    .password(this.properties.getPassword())
                    .type(PGSimpleDataSource.class)
                    .build();
        }
    }

    @Bean
    public ReactiveTransactionManager transactionManager(ConnectionFactory connectionFactory) {
        // Not the bare R2dbcTransactionManager: a cancellation during its BEGIN returned the connection to the
        // pool inside an open transaction (2026-10-15, see the class).
        return new CancelSafeR2dbcTransactionManager(connectionFactory);
    }

    @Bean
    @Override
    public R2dbcCustomConversions r2dbcCustomConversions() {
        List<Converter<?, ?>> converters = new ArrayList<>();
        return new R2dbcCustomConversions(getStoreConversions(), converters);
    }

}
