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
 * {@code s_system.job_schedule} contre un VRAI PostgreSQL (R2.3, ADR 0018) : le changelog Liquibase
 * du schéma, joué tel qu'en production, puis la réservation des échéances par deux planificateurs
 * CONCURRENTS. C'est la propriété qui compte : une échéance n'est jamais déclenchée deux fois.
 *
 * <p>Base : un conteneur {@code postgres:16-alpine} (Testcontainers), ou la base JETABLE désignée par
 * {@code GRAAL_TEST_POSTGRES_URL} / {@code _USER} / {@code _PASSWORD} — la même convention que
 * {@code FullContext}.
 *
 * <p>Nommé {@code *Test} et non {@code *IntegrationTests} À DESSEIN : failsafe est coupé par défaut
 * ({@code skip.integration.tests=true} du pom racine), et sous ce nom-là la preuve ne tournerait
 * jamais en CI.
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
        // Sous un build parallele (-T1C), le conteneur peut etre declare pret avant que son port mappe
        // accepte les connexions (refus constate le 2026-10-01, vert seul) : on reessaie, borne a 30 s.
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
    static void fin() {
        if (postgres != null) {
            postgres.stop();
        }
    }

    @BeforeEach
    void vider() {
        databaseClient.sql("delete from s_system.job_schedule").then().block();
    }

    private static PlannedJob planned(String jobId, Instant next) {
        return new PlannedJob("energie-demo", jobId, "* * * * *", "UTC", "infra-1", null, next);
    }

    @Test
    @DisplayName("save crée puis REMPLACE l'échéance d'un job (un PATCH du schedule)")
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
    @DisplayName("claimDue ne réserve que les échéances DUES, et avance chacune à la suivante")
    void seulementLesDues() {
        adapter.save(planned("due", NOW.minusSeconds(30))).block();
        adapter.save(planned("future", NOW.plusSeconds(30))).block();

        List<PlannedJob> reserves = adapter.claimDue(NOW, 20, p -> Optional.of(NOW.plusSeconds(60))).collectList().block();

        assertThat(reserves).extracting(PlannedJob::jobId).containsExactly("due");
        assertThat(reserves.getFirst().nextFireAt()).as("la valeur rendue est celle qui était DUE").isEqualTo(NOW.minusSeconds(30));
        assertThat(adapter.find("energie-demo", "due").block().nextFireAt()).isEqualTo(NOW.plusSeconds(60));
        assertThat(adapter.find("energie-demo", "future").block().nextFireAt()).isEqualTo(NOW.plusSeconds(30));
        // Rejouer au même instant ne rend plus rien : l'échéance a été consommée.
        assertThat(adapter.claimDue(NOW, 20, p -> Optional.of(NOW.plusSeconds(60))).collectList().block()).isEmpty();
    }

    @Test
    @DisplayName("une expression sans échéance suivante retire la ligne")
    void plusDEcheance() {
        adapter.save(planned("dernier", NOW.minusSeconds(1))).block();
        assertThat(adapter.claimDue(NOW, 20, p -> Optional.empty()).collectList().block()).hasSize(1);
        assertThat(adapter.find("energie-demo", "dernier").block()).isNull();
    }

    @Test
    @DisplayName("deux planificateurs CONCURRENTS : chaque échéance due est réservée une fois, et une seule")
    void jamaisDeuxFois() {
        IntStream.range(0, 30).forEach(i -> adapter.save(planned("job-" + i, NOW.minus(i + 1, ChronoUnit.SECONDS))).block());

        // L'avance de l'échéance est LENTE : la première transaction garde ses verrous assez longtemps
        // pour que la seconde tombe dessus. Sans SKIP LOCKED, elle attendrait puis relirait des lignes
        // déjà consommées ; sans FOR UPDATE, les deux réserveraient les mêmes.
        Function<PlannedJob, Optional<Instant>> lente = p -> {
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return Optional.of(NOW.plusSeconds(60));
        };
        List<PlannedJob> tous = Flux.merge(
                        adapter.claimDue(NOW, 20, lente).subscribeOn(Schedulers.boundedElastic()),
                        adapter.claimDue(NOW, 20, lente).subscribeOn(Schedulers.boundedElastic()),
                        adapter.claimDue(NOW, 20, lente).subscribeOn(Schedulers.boundedElastic()))
                .collectList().block();

        Set<String> vus = new HashSet<>();
        assertThat(tous).allSatisfy(p -> assertThat(vus.add(p.jobId())).as("réservé deux fois : " + p.jobId()).isTrue());
        assertThat(vus).hasSize(30);
        assertThat(adapter.claimDue(NOW, 100, lente).collectList().block()).as("plus rien de dû").isEmpty();
    }
}
