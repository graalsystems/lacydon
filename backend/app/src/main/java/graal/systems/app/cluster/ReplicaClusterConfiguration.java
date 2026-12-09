package graal.systems.app.cluster;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.app.liquibase.LiquibaseModule;
import graal.systems.jdbc.cluster.JdbcConnections;
import graal.systems.jdbc.cluster.LeaderElection;
import graal.systems.jdbc.cluster.LocalReplicaBus;
import graal.systems.jdbc.cluster.PostgresLeaderElection;
import graal.systems.jdbc.cluster.PostgresReplicaBus;
import graal.systems.jdbc.cluster.ReplicaBus;
import graal.systems.core.metrics.GraalMeter;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.r2dbc.core.DatabaseClient;

import java.time.Duration;

/**
 * Ce qui permet à {@code graal-api} de tourner à PLUSIEURS répliques (audit R3.6) : le canal de
 * diffusion entre répliques ({@link ReplicaBus}) et l'élection du leader du suivi des runs
 * ({@link LeaderElection}).
 *
 * <p>Les deux reposent sur la base PostgreSQL que l'application utilise déjà
 * ({@code LISTEN}/{@code NOTIFY}, verrou consultatif de session) : aucun composant nouveau à
 * déployer. Chacun tient UNE connexion JDBC dédiée, hors pool, ouverte avec la même URL que les
 * migrations ({@code graal.liquibase.jdbc-url}, sinon dérivée de {@code spring.r2dbc.url}) et les
 * mêmes identifiants — soit deux connexions de plus par réplique.</p>
 *
 * <p>Sans drapeau, à dessein : ce n'est pas une fonction qu'on coupe, c'est la condition pour
 * qu'une seconde réplique ne casse rien. Une base qui n'est pas PostgreSQL retombe sur les
 * implémentations en mémoire, correctes pour une seule réplique.</p>
 */
@Slf4j
@Configuration(proxyBeanMethods = false)
public class ReplicaClusterConfiguration {

    /** La clé du verrou du suivi des runs : « graal » en ASCII, puis {@code 0x57} (« W »). */
    public static final long RUN_WATCHER_LOCK = 0x677261616C000057L;

    private static final org.postgresql.Driver DRIVER = new org.postgresql.Driver();

    @Value("${graal.liquibase.jdbc-url:}")
    private String jdbcUrl;

    @Value("${spring.r2dbc.url:}")
    private String r2dbcUrl;

    @Value("${spring.r2dbc.username:}")
    private String username;

    @Value("${spring.r2dbc.password:}")
    private String password;

    String jdbcUrl() {
        if (this.jdbcUrl != null && !this.jdbcUrl.isBlank()) {
            return this.jdbcUrl.trim();
        }
        return LiquibaseModule.toJdbc(this.r2dbcUrl);
    }

    private boolean postgres() {
        return jdbcUrl().startsWith("jdbc:postgresql:");
    }

    @Bean
    public JdbcConnections replicaJdbcConnections() {
        String url = jdbcUrl();
        return () -> {
            java.util.Properties properties = new java.util.Properties();
            properties.setProperty("user", this.username == null ? "" : this.username);
            properties.setProperty("password", this.password == null ? "" : this.password);
            // Visible dans pg_stat_activity : « qui tient ce LISTEN, ce verrou ? »
            properties.setProperty("ApplicationName", "graal-api-replica");
            // Le pilote PostgreSQL DIRECTEMENT, pas DriverManager : DriverManager charge TOUS les
            // pilotes du classpath, dont celui de Snowflake, qui inscrit au passage SA copie ombrée
            // de BouncyCastle parmi les fournisseurs JCA (mesuré le 2026-10-02 : après un test qui
            // joue Liquibase, DeviceEnrollmentTest#pkcs12IterationCountIsBounded obtient le MAC
            // PKCS#12 de cette copie, « inappropriate parameter type »). Ne pas en rajouter.
            // Session en UTC, quel que soit le serveur ou la JVM (ADR 0031, étape 1).
            return graal.systems.jdbc.SessionTimeZone.jdbc(DRIVER.connect(url, properties));
        };
    }

    @Bean
    public ReplicaBus replicaBus(JdbcConnections replicaJdbcConnections, DatabaseClient databaseClient,
                                 @Value("${graal.cluster.replica-bus.poll:PT0.5S}") Duration poll) {
        if (!postgres()) {
            log.warn("Diffusion entre répliques EN MÉMOIRE (base non PostgreSQL) : une seule réplique de graal-api est correcte");
            return new LocalReplicaBus();
        }
        PostgresReplicaBus bus = new PostgresReplicaBus(replicaJdbcConnections, databaseClient, poll);
        bus.start();
        return bus;
    }

    @Bean
    public LeaderElection runEventWatcherLeadership(JdbcConnections replicaJdbcConnections,
                                                    ObjectProvider<MeterRegistry> meterRegistry,
                                                    @Value("${graal.cluster.leader.interval:PT5S}") Duration interval,
                                                    @Value("${graal.cluster.leader.lock:}") String lock) {
        MeterRegistry registry = meterRegistry.getIfAvailable(GraalMeter::noop);
        if (!postgres()) {
            log.warn("Élection du leader du suivi des runs ABSENTE (base non PostgreSQL) : une seule réplique de graal-api est correcte");
            LeaderElection.bindGauge(registry, "run-watcher", LeaderElection.ALWAYS);
            return LeaderElection.ALWAYS;
        }
        // Boucle locale seulement (GRAAL_CLUSTER_LEADER_LOCK, lot L04, 2026-10-10) : un graal-api de PREUVE qui
        // partage la base d'autres instances (dev/smoke/types-jvm-flux.sh) élit son propre leader, pour suivre
        // les runs de SON cluster. Jamais en dev ni en prod : deux leaders y suivraient les mêmes runs.
        long key = lock == null || lock.isBlank() ? RUN_WATCHER_LOCK : Long.decode(lock.trim());
        if (key != RUN_WATCHER_LOCK) {
            log.warn("Élection du leader sur la clé {} (graal.cluster.leader.lock) : instance de preuve isolée, jamais en dev ni en prod", lock);
        }
        PostgresLeaderElection election = new PostgresLeaderElection("run-watcher", key, replicaJdbcConnections, interval);
        election.start();
        LeaderElection.bindGauge(registry, "run-watcher", election);
        return election;
    }
}
