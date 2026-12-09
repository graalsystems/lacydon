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
     * S1 : {@code ConnectionFactoryBuilder.of(R2dbcProperties, Supplier)} n'existe plus en Boot 4 ;
     * l'assemblage depuis les propriétés est passé dans une classe de visibilité paquet
     * ({@code ConnectionFactoryOptionsInitializer}). On repart donc de l'URL, qui est le seul
     * réglage réellement utilisé par les {@code platform-*.yml} du projet, en y ajoutant
     * l'identifiant et le mot de passe (celui-ci vient d'Infisical, {@code POSTGRES_PASSWORD}).
     */
    @org.springframework.beans.factory.annotation.Value("${graal.db.statement-timeout:30s}")
    private String statementTimeout = "30s";

    @org.springframework.beans.factory.annotation.Value("${graal.db.lock-timeout:5s}")
    private String lockTimeout = "5s";

    /**
     * Un VRAI pool (2026-10-03). Jusque-là, cette méthode rendait la fabrique nue de l'URL
     * ({@code r2dbc:postgresql://…}) : AUCUN pool — une connexion (TLS compris face à Spilo) par
     * opération, sans plafond — et, l'autoconfiguration de Boot étant court-circuitée par ce bean,
     * {@code spring.r2dbc.pool.*} comme les {@code ConnectionFactoryOptionsBuilderCustomizer} étaient
     * ignorés en silence. Désormais :
     * <ul>
     *   <li>{@code ConnectionPool} réglé par {@code spring.r2dbc.pool.*} (délai d'acquisition : 503 au-delà) ;</li>
     *   <li>options de démarrage de session : {@code TimeZone=UTC} (ADR 0031), {@code statement_timeout}
     *       et {@code lock_timeout} ({@code graal.db.*}) — une requête bloquée par un verrou échoue au lieu
     *       d'attendre sans limite en gardant sa connexion.</li>
     * </ul>
     */
    // Type de retour EXACT (covariant) : l'AOT de Spring pose l'indice de réflexion de la méthode de
    // destruction sur le type DÉCLARÉ du bean. Déclaré `ConnectionFactory`, le binaire natif ne trouvait
    // pas `dispose` et refusait de démarrer (« Could not find a destroy method named 'dispose' »,
    // 2026-11-06, ADR 0107 « Natif »).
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
        // Défense en profondeur (2026-10-15) : une connexion ne sort ni ne rentre au pool dans une
        // transaction. La cause connue est fermée par CancelSafeR2dbcTransactionManager ; ceci rattrape
        // toute autre fuite au lieu d'empoisonner les requêtes suivantes (25P02).
        configuration.postAllocate(connection -> endLeakedTransaction(connection, "à la sortie du pool"));
        configuration.preRelease(connection -> endLeakedTransaction(connection, "au retour au pool"));
        return new io.r2dbc.pool.ConnectionPool(configuration.build());
    }

    /**
     * Termine ({@code ROLLBACK}) une transaction qu'une connexion porte encore en entrant ou en sortant du
     * pool, avec un WARN : c'est un défaut de l'appelant précédent (2026-10-15, `fix/connexion-transaction-avortee`).
     *
     * <p>Sans cela, la transaction fuyante passait à l'emprunteur suivant : ses instructions
     * s'exécutaient dedans (jamais validées en auto-commit, refusées en lecture seule), et dès que l'une
     * échouait, chaque requête servie par la connexion tombait en {@code 25P02 current transaction is
     * aborted} dès sa première instruction. {@code PooledConnection} ne rattrape que les transactions
     * ouvertes par SON {@code beginTransaction} et rendues par SON {@code close} — pas une connexion rendue
     * au pool par l'annulation d'une acquisition (voir {@link CancelSafeR2dbcTransactionManager}).</p>
     *
     * <p>L'état est celui du dernier {@code ReadyForQuery} reçu par le pilote : aucun aller-retour vers la base
     * pour une connexion saine.</p>
     */
    static org.reactivestreams.Publisher<Void> endLeakedTransaction(io.r2dbc.spi.Connection connection, String moment) {
        if (connection.isAutoCommit()) {
            return reactor.core.publisher.Mono.empty();
        }
        org.slf4j.LoggerFactory.getLogger(R2dbcConfiguration.class)
                .warn("Connexion R2DBC dans une transaction {} : ROLLBACK (une transaction a fui de la requête précédente)", moment);
        return connection.rollbackTransaction();
    }

    /** Les paramètres de démarrage d'une session R2DBC de graal-api. */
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
        // Pas le R2dbcTransactionManager nu : une annulation pendant son BEGIN rendait la connexion au
        // pool dans une transaction ouverte (2026-10-15, voir la classe).
        return new CancelSafeR2dbcTransactionManager(connectionFactory);
    }

    @Bean
    @Override
    public R2dbcCustomConversions r2dbcCustomConversions() {
        List<Converter<?, ?>> converters = new ArrayList<>();
        return new R2dbcCustomConversions(getStoreConversions(), converters);
    }

}
