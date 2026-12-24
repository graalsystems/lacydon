// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.storage.job.jdbc;

import graal.systems.system.PlannedJob;
import io.r2dbc.spi.ConnectionFactories;
import io.r2dbc.spi.ConnectionFactory;
import liquibase.integration.spring.SpringLiquibase;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.r2dbc.connection.R2dbcTransactionManager;
import org.springframework.r2dbc.core.DatabaseClient;
import org.testcontainers.postgresql.PostgreSQLContainer;
import reactor.core.publisher.Flux;
import reactor.core.scheduler.Schedulers;

import java.sql.Connection;
import java.sql.Statement;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code s_system.job_schedule} against a REAL PostgreSQL (R2.3, ADR 0018): the schema's Liquibase
 * changelog, run as in production, then the reservation of due times by two CONCURRENT
 * schedulers. This is the property that matters: a due time is never triggered twice.
 *
 * <p>Database: a {@code postgres:16-alpine} container (Testcontainers), or the DISPOSABLE database designated by
 * {@code GRAAL_TEST_POSTGRES_URL} / {@code _USER} / {@code _PASSWORD} — the same convention as
 * {@code FullContext}.
 *
 * <p>Named {@code *Test} and not {@code *IntegrationTests} ON PURPOSE: failsafe is disabled by default
 * ({@code skip.integration.tests=true} in the root pom), and under that name the proof would never run
 * in CI.
 */
class R2dbcJobScheduleRepositoryAdapterImplTest {

    private static final Instant NOW = Instant.parse("2026-09-30T10:00:00Z");

    private static PostgreSQLContainer postgres;
    private static DriverManagerDataSource dataSource;
    private static R2dbcJobScheduleRepositoryAdapterImpl adapter;
    private static DatabaseClient databaseClient;

    @BeforeAll
    static void base() throws Exception {
        String jdbcUrl;
        String r2dbcUrl;
        String user;
        String password;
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
        // Under a parallel build (-T1C), the container may be declared ready before its mapped port
        // accepts connections (refusal observed on 2026-10-01, green alone): we retry, bounded to 30 s.
        Connection first = null;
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
        try (Connection connection = first; Statement statement = connection.createStatement()) {
            statement.execute("CREATE SCHEMA IF NOT EXISTS s_system");
        }
        SpringLiquibase liquibase = new SpringLiquibase();
        liquibase.setResourceLoader(new DefaultResourceLoader());
        liquibase.setDataSource(dataSource);
        liquibase.setChangeLog("classpath:/db/changelog/db.changelog-job-master.xml");
        liquibase.setDefaultSchema("s_system");
        liquibase.setLiquibaseSchema("s_system");
        liquibase.setContexts("graal");
        liquibase.afterPropertiesSet();

        ConnectionFactory connectionFactory = ConnectionFactories.get(r2dbcUrl.replaceFirst("//", "//" + user + ":" + password + "@"));
        databaseClient = DatabaseClient.create(connectionFactory);
        adapter = new R2dbcJobScheduleRepositoryAdapterImpl(databaseClient, new R2dbcTransactionManager(connectionFactory));
    }

    @AfterAll
    static void end() {
        if (postgres != null) {
            postgres.stop();
        }
    }

    @BeforeEach
    void clear() {
        databaseClient.sql("delete from s_system.job_schedule").then().block();
    }

    private static PlannedJob planned(String jobId, Instant next) {
        return new PlannedJob("energie-demo", jobId, "* * * * *", "UTC", "infra-1", null, next);
    }

    @Test
    @DisplayName("save creates then REPLACES a job's due time (a PATCH of the schedule)")
    void saveUpsert() {
        adapter.save(planned("job-1", NOW)).block();
        adapter.save(new PlannedJob("energie-demo", "job-1", "0 3 * * *", "Europe/Paris", "infra-2", null, NOW.plusSeconds(3600))).block();

        PlannedJob lu = adapter.find("energie-demo", "job-1").block();
        assertThat(lu).isNotNull();
        assertThat(lu.cron()).isEqualTo("0 3 * * *");
        assertThat(lu.timezone()).isEqualTo("Europe/Paris");
        assertThat(lu.infrastructureId()).isEqualTo("infra-2");
        assertThat(lu.nextFireAt()).isEqualTo(NOW.plusSeconds(3600));
    }

    @Test
    @DisplayName("claimDue only reserves the DUE times, and advances each to the next one")
    void onlyTheDueOnes() {
        adapter.save(planned("due", NOW.minusSeconds(30))).block();
        adapter.save(planned("future", NOW.plusSeconds(30))).block();

        List<PlannedJob> reserves = adapter.claimDue(NOW, 20, p -> Optional.of(NOW.plusSeconds(60))).collectList().block();

        assertThat(reserves).extracting(PlannedJob::jobId).containsExactly("due");
        assertThat(reserves.getFirst().nextFireAt()).as("the returned value is the one that was DUE").isEqualTo(NOW.minusSeconds(30));
        assertThat(adapter.find("energie-demo", "due").block().nextFireAt()).isEqualTo(NOW.plusSeconds(60));
        assertThat(adapter.find("energie-demo", "future").block().nextFireAt()).isEqualTo(NOW.plusSeconds(30));
        // Replaying at the same instant returns nothing more: the due time has been consumed.
        assertThat(adapter.claimDue(NOW, 20, p -> Optional.of(NOW.plusSeconds(60))).collectList().block()).isEmpty();
    }

    @Test
    @DisplayName("an expression with no next due time removes the row")
    void noMoreDueDate() {
        adapter.save(planned("last", NOW.minusSeconds(1))).block();
        assertThat(adapter.claimDue(NOW, 20, p -> Optional.empty()).collectList().block()).hasSize(1);
        assertThat(adapter.find("energie-demo", "last").block()).isNull();
    }

    @Test
    @DisplayName("two CONCURRENT schedulers: each due time is reserved once, and only once")
    void neverTwice() {
        IntStream.range(0, 30).forEach(i -> adapter.save(planned("job-" + i, NOW.minus(i + 1, ChronoUnit.SECONDS))).block());

        // The advance of the due time is SLOW: the first transaction keeps its locks long enough
        // for the second to run into them. Without SKIP LOCKED, it would wait then reread rows
        // already consumed; without FOR UPDATE, both would reserve the same ones.
        Function<PlannedJob, Optional<Instant>> slow = p -> {
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return Optional.of(NOW.plusSeconds(60));
        };
        List<PlannedJob> all = Flux.merge(
                        adapter.claimDue(NOW, 20, slow).subscribeOn(Schedulers.boundedElastic()),
                        adapter.claimDue(NOW, 20, slow).subscribeOn(Schedulers.boundedElastic()),
                        adapter.claimDue(NOW, 20, slow).subscribeOn(Schedulers.boundedElastic()))
                .collectList().block();

        Set<String> seen = new HashSet<>();
        assertThat(all).allSatisfy(p -> assertThat(seen.add(p.jobId())).as("reserved twice: " + p.jobId()).isTrue());
        assertThat(seen).hasSize(30);
        assertThat(adapter.claimDue(NOW, 100, slow).collectList().block()).as("nothing due anymore").isEmpty();
    }
}
