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
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.reactivestreams.Publisher;
import org.springframework.boot.r2dbc.autoconfigure.R2dbcProperties;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.transaction.ReactiveTransactionManager;
import org.springframework.transaction.reactive.TransactionalOperator;
import org.springframework.transaction.support.DefaultTransactionDefinition;
import org.testcontainers.postgresql.PostgreSQLContainer;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Statement;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Une connexion ne retourne jamais au pool dans une transaction (2026-10-15,
 * `fix/connexion-transaction-avortee`).
 *
 * <p>Symptôme mesuré sur l'exécution {@code gardes} de {@code main} (8e9a0703) :
 * {@code SecretValueRotationContextTest} et {@code BillingCreditNoteSepaContextTest} en 500, cause
 * {@code [25P02] current transaction is aborted} sur la PREMIÈRE instruction de la requête — verts seuls.
 * Le journal du pilote ({@code io.r2dbc.postgresql.QUERY} et {@code PostgresqlConnection} en DEBUG) montrait
 * 8 fois {@code Skipping begin transaction because status is OPEN} : un {@code BEGIN READ ONLY} des lectures de
 * droits ({@code AbstractRbacService#hasAnyPermissions} : {@code flatMap(hasPermission).any(r -> r)}, qui
 * annule les lectures encore en cours dès qu'un droit est trouvé), annulé pendant son ouverture, laissé
 * ouvert, et la connexion reprise par la requête suivante.</p>
 *
 * <p>Base : un conteneur {@code postgres:16-alpine}, ou la base JETABLE de {@code GRAAL_TEST_POSTGRES_URL} —
 * la convention de {@code FullContext}.</p>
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
        // Sous -T1C, le port mappé peut refuser un instant après le démarrage déclaré (constaté le 2026-10-01).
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
            statement.execute("create table if not exists fuite_transaction(marque text)");
        }
    }

    @AfterAll
    static void fin() {
        if (postgres != null) {
            postgres.stop();
        }
    }

    @BeforeEach
    void vider() throws Exception {
        try (java.sql.Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("delete from fuite_transaction");
        }
    }

    private static long lignes(String marque) throws Exception {
        try (java.sql.Connection connection = dataSource.getConnection();
             java.sql.PreparedStatement statement = connection.prepareStatement("select count(*) from fuite_transaction where marque = ?")) {
            statement.setString(1, marque);
            try (java.sql.ResultSet rs = statement.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        }
    }

    /** UNE connexion : l'emprunteur suivant reçoit forcément celle que le précédent a rendue. */
    private static ConnectionPool poolOfOne() {
        ConnectionFactory raw = ConnectionFactories.get(r2dbcUrl.replaceFirst("//", "//" + user + ":" + password + "@"));
        return new ConnectionPool(ConnectionPoolConfiguration.builder(raw)
                .initialSize(1).maxSize(1).maxAcquireTime(Duration.ofSeconds(5)).build());
    }

    /** Le pool de PRODUCTION ({@link R2dbcConfiguration#connectionFactory()}), réduit à une connexion. */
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
     * Une fabrique dont la connexion, une fois son {@code BEGIN} exécuté et AVANT que l'ouverture ne rende la
     * main au gestionnaire de transactions, déclenche {@code trigger} (une fois) : la fenêtre exacte où une
     * annulation laissait la transaction ouverte.
     */
    private static ConnectionFactory annulantPendantLeBegin(ConnectionFactory pool, Runnable trigger) {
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
    @DisplayName("une transaction annulée pendant son BEGIN ne passe pas à l'emprunteur suivant (racine)")
    void aBeginCancelledInFlightLeavesNoTransaction() throws Exception {
        ConnectionPool pool = poolOfOne();
        try {
            Sinks.One<Boolean> cancel = Sinks.one();
            ConnectionFactory factory = annulantPendantLeBegin(pool, () -> cancel.tryEmitValue(true));
            // Le gestionnaire de PRODUCTION (R2dbcConfiguration#transactionManager).
            ReactiveTransactionManager transactions = new R2dbcConfiguration(new R2dbcProperties()).transactionManager(factory);
            DatabaseClient client = DatabaseClient.create(factory);

            DefaultTransactionDefinition readOnly = new DefaultTransactionDefinition();
            readOnly.setReadOnly(true);
            // Une lecture en transaction de lecture seule, annulée pendant l'ouverture de sa transaction
            // (comme le fait `any` sur les lectures de droits encore en cours).
            Object lu = TransactionalOperator.create(transactions, readOnly)
                    .transactional(client.sql("select 1").map(row -> 1).one())
                    .takeUntilOther(cancel.asMono())
                    .block(Duration.ofSeconds(10));
            assertThat(lu).as("la lecture est bien annulée avant tout résultat").isNull();

            // L'emprunteur suivant, sur la MÊME connexion : une écriture en transaction.
            // Avant le correctif : « cannot execute INSERT in a read-only transaction » (25006).
            TransactionalOperator.create(transactions)
                    .transactional(client.sql("insert into fuite_transaction(marque) values ('apres-annulation')").fetch().rowsUpdated())
                    .block(Duration.ofSeconds(10));
            assertThat(lignes("apres-annulation")).as("l'écriture suivante est validée").isEqualTo(1);

            // Et hors transaction (auto-commit) : avant, l'instruction restait dans la transaction fuyante.
            client.sql("insert into fuite_transaction(marque) values ('auto-commit')").fetch().rowsUpdated().block(Duration.ofSeconds(10));
            assertThat(lignes("auto-commit")).isEqualTo(1);
        } finally {
            pool.disposeLater().block(Duration.ofSeconds(10));
        }
    }

    @Test
    @DisplayName("défense : une connexion rendue (close) dans une transaction ouverte à la main en ressort propre")
    void aConnectionClosedInsideATransactionIsRolledBack() throws Exception {
        ConnectionPool pool = productionPoolOfOne();
        try {
            // BEGIN joué comme une instruction : PooledConnection ne le voit pas, son close() ne l'annulait pas.
            Mono.usingWhen(Mono.from(pool.create()),
                            c -> Mono.from(c.createStatement("BEGIN READ ONLY").execute()).flatMap(r -> Mono.from(r.getRowsUpdated())).then(),
                            Connection::close)
                    .block(Duration.ofSeconds(10));

            DatabaseClient.create(pool).sql("insert into fuite_transaction(marque) values ('apres-close')").fetch().rowsUpdated()
                    .block(Duration.ofSeconds(10));
            assertThat(lignes("apres-close")).isEqualTo(1);
        } finally {
            pool.disposeLater().block(Duration.ofSeconds(10));
        }
    }

    @Test
    @DisplayName("défense : une connexion rendue au pool par l'annulation de son acquisition en ressort propre")
    void aConnectionReleasedByACancelledAcquisitionIsRolledBack() throws Exception {
        ConnectionPool pool = productionPoolOfOne();
        try {
            // r2dbc-pool rend la connexion BRUTE au pool quand l'acquisition est annulée, même après l'avoir
            // émise : ni PooledConnection#close ni preRelease. Seul postAllocate le voit, à la sortie suivante.
            CountDownLatch begun = new CountDownLatch(1);
            reactor.core.Disposable pending = Mono.from(pool.create())
                    .flatMap(c -> Mono.from(c.createStatement("BEGIN READ ONLY").execute())
                            .flatMap(r -> Mono.from(r.getRowsUpdated()))
                            .then(Mono.fromRunnable(begun::countDown))
                            .then(Mono.never()))
                    .subscribe();
            assertThat(begun.await(10, TimeUnit.SECONDS)).isTrue();
            pending.dispose();

            DatabaseClient.create(pool).sql("insert into fuite_transaction(marque) values ('apres-annulation-acquisition')").fetch().rowsUpdated()
                    .block(Duration.ofSeconds(10));
            assertThat(lignes("apres-annulation-acquisition")).isEqualTo(1);
        } finally {
            pool.disposeLater().block(Duration.ofSeconds(10));
        }
    }
}
