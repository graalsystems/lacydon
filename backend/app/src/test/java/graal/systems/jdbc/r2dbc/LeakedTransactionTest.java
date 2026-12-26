package graal.systems.jdbc.r2dbc;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import io.r2dbc.pool.ConnectionPool;
import io.r2dbc.pool.ConnectionPoolConfiguration;
import io.r2dbc.spi.Connection;
import io.r2dbc.spi.ConnectionFactories;
import io.r2dbc.spi.ConnectionFactory;
import io.r2dbc.spi.ConnectionFactoryMetadata;
import io.r2dbc.spi.R2dbcNonTransientResourceException;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.reactivestreams.Publisher;
import org.springframework.boot.r2dbc.autoconfigure.R2dbcProperties;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.ReactiveTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.reactive.TransactionContextManager;
import org.springframework.transaction.reactive.TransactionalOperator;
import org.springframework.transaction.support.DefaultTransactionDefinition;
import org.testcontainers.postgresql.PostgreSQLContainer;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.test.StepVerifier;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Statement;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A connection never returns to the pool inside a transaction (2026-10-15,
 * `fix/connexion-transaction-avortee`), and it always returns (2026-12-26).
 *
 * <p>Symptom measured on the {@code guards} run of {@code main} (8e9a0703):
 * {@code SecretValueRotationContextTest} and {@code BillingCreditNoteSepaContextTest} in 500, cause
 * {@code [25P02] current transaction is aborted} on the FIRST statement of the request — green on their own.
 * The driver's log ({@code io.r2dbc.postgresql.QUERY} and {@code PostgresqlConnection} at DEBUG) showed
 * {@code Skipping begin transaction because status is OPEN} 8 times: a {@code BEGIN READ ONLY} of the permission
 * reads ({@code AbstractRbacService#hasAnyPermissions}: {@code flatMap(hasPermission).any(r -> r)}, which
 * cancels the reads still in progress as soon as a permission is found), cancelled during its opening, left
 * open, and the connection taken by the next request.</p>
 *
 * <p>Symptom measured on a running server (2026-12-26): 4 of the 10 connections of the pool lost in two hours of
 * ordinary use, {@code idle in transaction} for PostgreSQL, their last statement {@code BEGIN READ ONLY}, and nothing in
 * the log. The same reads, repeated: 9 of 10 lost after 11,663 of them. The cancellation had come once the
 * {@code BEGIN} was answered and before the transaction reached its caller.</p>
 *
 * <p>Database: a {@code postgres:16-alpine} container, or the DISPOSABLE database of
 * {@code GRAAL_TEST_POSTGRES_URL} — the convention of {@code FullContext}.</p>
 */
class LeakedTransactionTest {

    private static PostgreSQLContainer postgres;
    private static DriverManagerDataSource dataSource;
    private static String r2dbcUrl;
    private static String user;
    private static String password;

    @BeforeAll
    static void base() throws Exception {
        String jdbcUrl;
        String external = System.getenv("GRAAL_TEST_POSTGRES_URL");
        if (external != null && !external.isBlank()) {
            jdbcUrl = external;
            r2dbcUrl = external.replaceFirst("^jdbc:", "r2dbc:") + (external.contains("?") ? "&" : "?") + "sslMode=disable";
            user = Optional.ofNullable(System.getenv("GRAAL_TEST_POSTGRES_USER")).orElse("postgres");
            password = Optional.ofNullable(System.getenv("GRAAL_TEST_POSTGRES_PASSWORD")).orElse("");
        } else {
            postgres = new PostgreSQLContainer("postgres:16-alpine").withDatabaseName("graal").withUsername("graal").withPassword("graal");
            postgres.start();
            jdbcUrl = postgres.getJdbcUrl();
            r2dbcUrl = "r2dbc:postgresql://" + postgres.getHost() + ":" + postgres.getMappedPort(5432) + "/graal?sslMode=disable";
            user = "graal";
            password = "graal";
        }
        dataSource = new DriverManagerDataSource(jdbcUrl, user, password);
        // Under -T1C, the mapped port may refuse a moment after the declared startup (observed on 2026-10-01).
        java.sql.Connection first = null;
        for (int attempt = 1; first == null; attempt++) {
            try {
                first = dataSource.getConnection();
            } catch (java.sql.SQLException e) {
                if (attempt >= 30) {
                    throw e;
                }
                Thread.sleep(1000);
            }
        }
        try (java.sql.Connection connection = first; Statement statement = connection.createStatement()) {
            statement.execute("create table if not exists leak_transaction(brand text)");
        }
    }

    @AfterAll
    static void end() {
        if (postgres != null) {
            postgres.stop();
        }
    }

    @BeforeEach
    void clear() throws Exception {
        try (java.sql.Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("delete from leak_transaction");
        }
    }

    private static long lines(String marker) throws Exception {
        try (java.sql.Connection connection = dataSource.getConnection();
             java.sql.PreparedStatement statement = connection.prepareStatement("select count(*) from leak_transaction where brand = ?")) {
            statement.setString(1, marker);
            try (java.sql.ResultSet rs = statement.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        }
    }

    /** ONE connection: the next borrower necessarily receives the one the previous one returned. */
    private static ConnectionPool poolOfOne() {
        ConnectionFactory raw = ConnectionFactories.get(r2dbcUrl.replaceFirst("//", "//" + user + ":" + password + "@"));
        return new ConnectionPool(ConnectionPoolConfiguration.builder(raw)
                .initialSize(1).maxSize(1).maxAcquireTime(Duration.ofSeconds(5)).build());
    }

    /** The PRODUCTION pool ({@link R2dbcConfiguration#connectionFactory()}), reduced to one connection. */
    private static ConnectionPool productionPoolOfOne() {
        R2dbcProperties properties = new R2dbcProperties();
        properties.setUrl(r2dbcUrl);
        properties.setUsername(user);
        properties.setPassword(password);
        properties.getPool().setInitialSize(1);
        properties.getPool().setMaxSize(1);
        properties.getPool().setMaxAcquireTime(Duration.ofSeconds(5));
        return (ConnectionPool) new R2dbcConfiguration(properties).connectionFactory();
    }

    /**
     * A factory whose connection, once its {@code BEGIN} is executed and BEFORE the opening hands control back
     * to the transaction manager, fires {@code trigger} (once): the first window where a
     * cancellation left the transaction open.
     */
    private static ConnectionFactory runningOnceBegun(ConnectionFactory pool, Runnable trigger) {
        AtomicBoolean armed = new AtomicBoolean(true);
        return new ConnectionFactory() {
            @Override
            public Publisher<? extends Connection> create() {
                return Mono.from(pool.create()).map(connection -> (Connection) Proxy.newProxyInstance(
                        LeakedTransactionTest.class.getClassLoader(), new Class<?>[]{Connection.class},
                        (proxy, method, args) -> {
                            Object result;
                            try {
                                result = method.invoke(connection, args);
                            } catch (InvocationTargetException e) {
                                throw e.getCause();
                            }
                            if (method.getName().equals("beginTransaction") && armed.getAndSet(false)) {
                                return Mono.from((Publisher<?>) result).then(Mono.fromRunnable(trigger));
                            }
                            return result;
                        }));
            }

            @Override
            public ConnectionFactoryMetadata getMetadata() {
                return pool.getMetadata();
            }
        };
    }

    @Test
    @DisplayName("a transaction cancelled during its BEGIN does not pass to the next borrower (root cause)")
    void aBeginCancelledInFlightLeavesNoTransaction() throws Exception {
        ConnectionPool pool = poolOfOne();
        try {
            Sinks.One<Boolean> cancel = Sinks.one();
            ConnectionFactory factory = runningOnceBegun(pool, () -> cancel.tryEmitValue(true));
            // The PRODUCTION manager (R2dbcConfiguration#transactionManager).
            ReactiveTransactionManager transactions = new R2dbcConfiguration(new R2dbcProperties()).transactionManager(factory);
            DatabaseClient client = DatabaseClient.create(factory);

            DefaultTransactionDefinition readOnly = new DefaultTransactionDefinition();
            readOnly.setReadOnly(true);
            // A read in a read-only transaction, cancelled while its transaction is opening
            // (as `any` does on the permission reads still in progress).
            Object lu = TransactionalOperator.create(transactions, readOnly)
                    .transactional(client.sql("select 1").map(row -> 1).one())
                    .takeUntilOther(cancel.asMono())
                    .block(Duration.ofSeconds(10));
            assertThat(lu).as("the read is indeed cancelled before any result").isNull();

            // The next borrower, on the SAME connection: a write in a transaction.
            // Before the fix: "cannot execute INSERT in a read-only transaction" (25006).
            TransactionalOperator.create(transactions)
                    .transactional(client.sql("insert into leak_transaction(brand) values ('after-cancellation')").fetch().rowsUpdated())
                    .block(Duration.ofSeconds(10));
            assertThat(lines("after-cancellation")).as("the following write is committed").isEqualTo(1);

            // And outside a transaction (auto-commit): before, the statement stayed in the leaking transaction.
            client.sql("insert into leak_transaction(brand) values ('auto-commit')").fetch().rowsUpdated().block(Duration.ofSeconds(10));
            assertThat(lines("auto-commit")).isEqualTo(1);
        } finally {
            pool.disposeLater().block(Duration.ofSeconds(10));
        }
    }

    @Test
    @DisplayName("a transaction cancelled between its BEGIN and its handing over gives its connection back")
    void aTransactionThatNobodyReceivedIsRolledBack() throws Exception {
        ConnectionPool pool = poolOfOne();
        try {
            AtomicBoolean begun = new AtomicBoolean();
            Sinks.One<Boolean> cancel = Sinks.one();
            ConnectionFactory factory = runningOnceBegun(pool, () -> begun.set(true));
            ReactiveTransactionManager transactions = new R2dbcConfiguration(new R2dbcProperties()).transactionManager(factory);
            DatabaseClient client = DatabaseClient.create(factory);

            // Spring reads the name of the transaction once more AFTER its BEGIN, to prepare the synchronization, and
            // before it hands the transaction over: the second window.
            TransactionDefinition readOnly = new TransactionDefinition() {
                @Override
                public boolean isReadOnly() {
                    return true;
                }

                @Override
                public String getName() {
                    if (begun.get()) {
                        cancel.tryEmitValue(true);
                    }
                    return null;
                }
            };
            Object read = TransactionalOperator.create(transactions, readOnly)
                    .transactional(client.sql("select 1").map(row -> 1).one())
                    .takeUntilOther(cancel.asMono())
                    .block(Duration.ofSeconds(10));
            assertThat(read).as("the read is indeed cancelled before any result").isNull();
            assertThat(begun).as("and its transaction was opened").isTrue();

            // The only connection of the pool. Before the fix it was taken for ever: "Connection acquisition timed out".
            TransactionalOperator.create(transactions)
                    .transactional(client.sql("insert into leak_transaction(brand) values ('after-handing-over')").fetch().rowsUpdated())
                    .block(Duration.ofSeconds(10));
            assertThat(lines("after-handing-over")).as("the following write is committed").isEqualTo(1);
        } finally {
            pool.disposeLater().block(Duration.ofSeconds(10));
        }
    }

    @Test
    @DisplayName("a caller that left while its transaction opened owes nothing, even one that is not usingWhen")
    void aCallerThatLeftOwesNothing() throws Exception {
        ConnectionPool pool = poolOfOne();
        try {
            Sinks.One<Boolean> cancel = Sinks.one();
            ConnectionFactory factory = runningOnceBegun(pool, () -> cancel.tryEmitValue(true));
            ReactiveTransactionManager transactions = new R2dbcConfiguration(new R2dbcProperties()).transactionManager(factory);

            // usingWhen, behind TransactionalOperator and @Transactional, ends a transaction that reaches it late.
            // A caller of the manager itself does not: a transaction is not handed over to someone who has left.
            Object received = transactions.getReactiveTransaction(null)
                    .contextWrite(TransactionContextManager.getOrCreateContext())
                    .contextWrite(TransactionContextManager.getOrCreateContextHolder())
                    .takeUntilOther(cancel.asMono())
                    .block(Duration.ofSeconds(10));
            assertThat(received).isNull();

            DatabaseClient.create(factory).sql("insert into leak_transaction(brand) values ('after-leaving')").fetch().rowsUpdated()
                    .block(Duration.ofSeconds(10));
            assertThat(lines("after-leaving")).isEqualTo(1);
        } finally {
            pool.disposeLater().block(Duration.ofSeconds(10));
        }
    }

    @Test
    @DisplayName("an opening that fails tells its caller, and one that nobody asked for takes no connection")
    void anOpeningThatFailsAndOneNobodyAskedFor() {
        AtomicInteger connections = new AtomicInteger();
        ConnectionFactory unreachable = new ConnectionFactory() {
            @Override
            public Publisher<? extends Connection> create() {
                return Mono.defer(() -> {
                    connections.incrementAndGet();
                    return Mono.error(new R2dbcNonTransientResourceException("no database"));
                });
            }

            @Override
            public ConnectionFactoryMetadata getMetadata() {
                return () -> "unreachable";
            }
        };
        ReactiveTransactionManager transactions = new R2dbcConfiguration(new R2dbcProperties()).transactionManager(unreachable);

        StepVerifier.create(transactions.getReactiveTransaction(null), 0).thenCancel().verify(Duration.ofSeconds(5));
        assertThat(connections).as("nothing asked, nothing opened").hasValue(0);

        StepVerifier.create(TransactionalOperator.create(transactions).transactional(Mono.just(1)))
                .expectError(CannotCreateTransactionException.class)
                .verify(Duration.ofSeconds(5));
        assertThat(connections).hasValue(1);
    }

    @Test
    @DisplayName("defense: a connection returned (close) inside a transaction opened by hand comes out clean")
    void aConnectionClosedInsideATransactionIsRolledBack() throws Exception {
        ConnectionPool pool = productionPoolOfOne();
        try {
            // BEGIN executed as a statement: PooledConnection does not see it, its close() did not roll it back.
            Mono.usingWhen(Mono.from(pool.create()),
                            c -> Mono.from(c.createStatement("BEGIN READ ONLY").execute()).flatMap(r -> Mono.from(r.getRowsUpdated())).then(),
                            Connection::close)
                    .block(Duration.ofSeconds(10));

            DatabaseClient.create(pool).sql("insert into leak_transaction(brand) values ('after-close')").fetch().rowsUpdated()
                    .block(Duration.ofSeconds(10));
            assertThat(lines("after-close")).isEqualTo(1);
        } finally {
            pool.disposeLater().block(Duration.ofSeconds(10));
        }
    }

    @Test
    @DisplayName("defense: a connection returned to the pool by cancelling its acquisition comes out clean")
    void aConnectionReleasedByACancelledAcquisitionIsRolledBack() throws Exception {
        ConnectionPool pool = productionPoolOfOne();
        try {
            // r2dbc-pool returns the RAW connection to the pool when the acquisition is cancelled, even after having
            // emitted it: neither PooledConnection#close nor preRelease. Only postAllocate sees it, on the next borrow.
            CountDownLatch begun = new CountDownLatch(1);
            reactor.core.Disposable pending = Mono.from(pool.create())
                    .flatMap(c -> Mono.from(c.createStatement("BEGIN READ ONLY").execute())
                            .flatMap(r -> Mono.from(r.getRowsUpdated()))
                            .then(Mono.fromRunnable(begun::countDown))
                            .then(Mono.never()))
                    .subscribe();
            assertThat(begun.await(10, TimeUnit.SECONDS)).isTrue();
            pending.dispose();

            DatabaseClient.create(pool).sql("insert into leak_transaction(brand) values ('after-cancellation-acquisition')").fetch().rowsUpdated()
                    .block(Duration.ofSeconds(10));
            assertThat(lines("after-cancellation-acquisition")).isEqualTo(1);
        } finally {
            pool.disposeLater().block(Duration.ofSeconds(10));
        }
    }
}
