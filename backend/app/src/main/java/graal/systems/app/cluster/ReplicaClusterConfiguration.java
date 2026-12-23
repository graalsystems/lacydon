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
 * What allows {@code graal-api} to run with SEVERAL replicas (audit R3.6): the broadcast
 * channel between replicas ({@link ReplicaBus}) and the leader election for run monitoring
 * ({@link LeaderElection}).
 *
 * <p>Both rely on the PostgreSQL database that the application already uses
 * ({@code LISTEN}/{@code NOTIFY}, session advisory lock): no new component to
 * deploy. Each holds ONE dedicated JDBC connection, outside the pool, opened with the same URL as the
 * migrations ({@code graal.liquibase.jdbc-url}, otherwise derived from {@code spring.r2dbc.url}) and the
 * same credentials — that is, two more connections per replica.</p>
 *
 * <p>No flag, on purpose: this is not a feature to switch off, it is the condition for a
 * second replica to break nothing. A database that is not PostgreSQL falls back on the
 * in-memory implementations, correct for a single replica.</p>
 */
@Slf4j
@Configuration(proxyBeanMethods = false)
public class ReplicaClusterConfiguration {

    /** The key of the run monitoring lock: "graal" in ASCII, then {@code 0x57} ("W"). */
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
            // Visible in pg_stat_activity: "who holds this LISTEN, this lock?"
            properties.setProperty("ApplicationName", "graal-api-replica");
            // The PostgreSQL driver DIRECTLY, not DriverManager: DriverManager loads ALL the
            // drivers on the classpath, including Snowflake's, which along the way registers ITS shaded copy
            // of BouncyCastle among the JCA providers (measured on 2026-10-02: after a test that
            // runs Liquibase, DeviceEnrollmentTest#pkcs12IterationCountIsBounded gets the PKCS#12 MAC
            // from that copy, "inappropriate parameter type"). Do not add any.
            // Session in UTC, whatever the server or the JVM (ADR 0031, step 1).
            return graal.systems.jdbc.SessionTimeZone.jdbc(DRIVER.connect(url, properties));
        };
    }

    @Bean
    public ReplicaBus replicaBus(JdbcConnections replicaJdbcConnections, DatabaseClient databaseClient,
                                 @Value("${graal.cluster.replica-bus.poll:PT0.5S}") Duration poll) {
        if (!postgres()) {
            log.warn("IN-MEMORY broadcast between replicas (non-PostgreSQL database): only a single graal-api replica is correct");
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
            log.warn("NO leader election for run tracking (non-PostgreSQL database): only a single graal-api replica is correct");
            LeaderElection.bindGauge(registry, "run-watcher", LeaderElection.ALWAYS);
            return LeaderElection.ALWAYS;
        }
        // Local loop only (GRAAL_CLUSTER_LEADER_LOCK, lot L04, 2026-10-10): a PROOF graal-api that
        // shares the database of other instances (dev/smoke/types-jvm-flux.sh) elects its own leader, to monitor
        // the runs of ITS cluster. Never in dev or prod: two leaders would monitor the same runs there.
        long key = lock == null || lock.isBlank() ? RUN_WATCHER_LOCK : Long.decode(lock.trim());
        if (key != RUN_WATCHER_LOCK) {
            log.warn("Leader election on key {} (graal.cluster.leader.lock): isolated proof instance, never in dev or prod", lock);
        }
        PostgresLeaderElection election = new PostgresLeaderElection("run-watcher", key, replicaJdbcConnections, interval);
        election.start();
        LeaderElection.bindGauge(registry, "run-watcher", election);
        return election;
    }
}
