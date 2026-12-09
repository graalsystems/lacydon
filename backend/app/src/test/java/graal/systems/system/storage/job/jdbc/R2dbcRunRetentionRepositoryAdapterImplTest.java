// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.storage.job.jdbc;

import graal.systems.core.Tenant;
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
import org.springframework.r2dbc.core.DatabaseClient;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.sql.Connection;
import java.sql.Statement;
import graal.systems.system.RunMeasure;
import java.time.Instant;
import java.util.Map;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code s_system.run_log} et {@code s_system.run_report} (lots L3 et L4, ADR 0083 §4) contre un VRAI PostgreSQL :
 * le changelog Liquibase du schéma, joué tel qu'en production, puis l'adaptateur R2DBC (upsert, lecture,
 * purge à 30 jours, suppression par job, run et locataire, cloisonnement des locataires).
 *
 * <p>Base : un conteneur {@code postgres:16-alpine} (Testcontainers), ou la base JETABLE désignée par
 * {@code GRAAL_TEST_POSTGRES_URL} / {@code _USER} / {@code _PASSWORD}. Nommé {@code *Test} et non
 * {@code *IntegrationTests} à dessein : failsafe est coupé par défaut.
 */
class R2dbcRunRetentionRepositoryAdapterImplTest {

    private static final Instant NOW = Instant.parse("2026-09-30T10:00:00Z");

    private static PostgreSQLContainer postgres;
    private static DriverManagerDataSource dataSource;
    private static R2dbcRunRetentionRepositoryAdapterImpl adapter;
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
        adapter = new R2dbcRunRetentionRepositoryAdapterImpl(databaseClient);
    }

    @AfterAll
    static void fin() {
        if (postgres != null) {
            postgres.stop();
        }
    }

    @BeforeEach
    void vider() {
        databaseClient.sql("delete from s_system.run_log").then().block();
        databaseClient.sql("delete from s_system.run_report").then().block();
        databaseClient.sql("delete from s_system.run_metric").then().block();
    }

    private static final Instant T0 = Instant.parse("2026-10-21T10:00:00Z");

    private static Tenant tenant(String id) {
        Tenant t = new Tenant();
        t.setId(id);
        return t;
    }

    private static final Tenant A = tenant("tenant-a");
    private static final Tenant B = tenant("tenant-b");

    private static long count(String table) {
        return databaseClient.sql("select count(*) as n from s_system." + table).map((row, meta) -> row.get("n", Long.class)).one().block();
    }

    /** Journal et rapport d'un run, rangés chez {@code tenant}. */
    private static void keep(Tenant tenant, String jobId, String runId, Instant at) {
        adapter.saveLog(tenant, jobId, runId, "ligne de " + runId, false, at).block();
        adapter.saveReport(tenant, jobId, runId, "{\"steps\":[]}", at).block();
    }

    @Test
    @DisplayName("save puis find : le journal et le rapport reviennent tels que rangés ; un run inconnu ne rend rien")
    void saveAndFind() {
        adapter.saveLog(A, "job-1", "run-1", "ligne 1\nligne 2", true, T0).block();
        adapter.saveReport(A, "job-1", "run-1", "{\"steps\":[{\"id\":\"s\"}]}", T0).block();

        assertThat(adapter.findLog(A, "run-1").block()).isEqualTo("ligne 1\nligne 2");
        assertThat(adapter.findReport(A, "run-1").block()).contains("\"id\":\"s\"");
        assertThat(adapter.findLog(A, "inconnu").block()).isNull();
        assertThat(adapter.findReport(A, "inconnu").block()).isNull();
        assertThat(databaseClient.sql("select truncated from s_system.run_log where run_id = 'run-1'")
                .map((row, meta) -> row.get("truncated", Boolean.class)).one().block()).isTrue();
    }

    @Test
    @DisplayName("ranger deux fois le même run REMPLACE la ligne (un seul par locataire et run)")
    void upsertReplaces() {
        adapter.saveLog(A, "job-1", "run-1", "ancien", false, T0).block();
        adapter.saveLog(A, "job-1", "run-1", "nouveau", false, T0.plusSeconds(5)).block();
        adapter.saveReport(A, "job-1", "run-1", "{\"v\":1}", T0).block();
        adapter.saveReport(A, "job-1", "run-1", "{\"v\":2}", T0).block();

        assertThat(count("run_log")).isEqualTo(1);
        assertThat(count("run_report")).isEqualTo(1);
        assertThat(adapter.findLog(A, "run-1").block()).isEqualTo("nouveau");
        assertThat(adapter.findReport(A, "run-1").block()).contains("\"v\":2");
    }

    @Test
    @DisplayName("deux locataires avec le même identifiant de run ne se voient pas")
    void tenantsAreIsolated() {
        adapter.saveLog(A, "job-1", "run-1", "chez A", false, T0).block();
        adapter.saveLog(B, "job-1", "run-1", "chez B", false, T0).block();

        assertThat(adapter.findLog(A, "run-1").block()).isEqualTo("chez A");
        assertThat(adapter.findLog(B, "run-1").block()).isEqualTo("chez B");
    }

    @Test
    @DisplayName("purgeBefore supprime ce qui est plus ancien que la date, pour tous les locataires, journal et rapport")
    void purgeBeforeRemovesOldRowsOfEveryTenant() {
        keep(A, "job-1", "vieux-a", T0.minusSeconds(40L * 86400));
        keep(B, "job-1", "vieux-b", T0.minusSeconds(31L * 86400));
        keep(A, "job-1", "recent", T0.minusSeconds(86400));

        Long deleted = adapter.purgeBefore(T0.minusSeconds(30L * 86400)).block();

        assertThat(deleted).isEqualTo(4L);
        assertThat(adapter.findLog(A, "recent").block()).isNotNull();
        assertThat(adapter.findReport(A, "recent").block()).isNotNull();
        assertThat(adapter.findLog(A, "vieux-a").block()).isNull();
        assertThat(adapter.findReport(B, "vieux-b").block()).isNull();
    }

    @Test
    @DisplayName("deleteForJobs : tous les runs des jobs donnés, chez ce locataire seulement")
    void deleteForJobs() {
        keep(A, "job-1", "r1", T0);
        keep(A, "job-1", "r2", T0);
        keep(A, "job-2", "r3", T0);
        keep(A, "job-3", "r4", T0);
        keep(B, "job-1", "r1", T0);

        assertThat(adapter.deleteForJobs(A, List.of("job-1", "job-2")).block()).isEqualTo(6L);
        assertThat(adapter.deleteForJobs(A, List.of()).block()).isZero();

        assertThat(adapter.findLog(A, "r1").block()).isNull();
        assertThat(adapter.findReport(A, "r3").block()).isNull();
        assertThat(adapter.findLog(A, "r4").block()).as("job-3 n'est pas concerné").isNotNull();
        assertThat(adapter.findLog(B, "r1").block()).as("un autre locataire n'est pas concerné").isNotNull();
        assertThat(adapter.findReport(B, "r1").block()).isNotNull();
    }

    @Test
    @DisplayName("deleteForRun : un seul run, journal et rapport")
    void deleteForRun() {
        keep(A, "job-1", "r1", T0);
        keep(A, "job-1", "r2", T0);
        keep(B, "job-1", "r1", T0);

        assertThat(adapter.deleteForRun(A, "r1").block()).isEqualTo(2L);

        assertThat(adapter.findLog(A, "r1").block()).isNull();
        assertThat(adapter.findReport(A, "r1").block()).isNull();
        assertThat(adapter.findLog(A, "r2").block()).isNotNull();
        assertThat(adapter.findLog(B, "r1").block()).isNotNull();
    }

    @Test
    @DisplayName("deleteForTenant : tout le locataire, rien chez les autres")
    void deleteForTenant() {
        keep(A, "job-1", "r1", T0);
        keep(A, "job-2", "r2", T0);
        keep(B, "job-1", "r1", T0);

        assertThat(adapter.deleteForTenant(A).block()).isEqualTo(4L);

        assertThat(count("run_log")).isEqualTo(1);
        assertThat(count("run_report")).isEqualTo(1);
        assertThat(adapter.findLog(B, "r1").block()).isNotNull();
    }

    private static RunMeasure measure(String name, double value, String unit, Map<String, String> dims) {
        return new RunMeasure(name, value, unit, dims);
    }

    @Test
    @DisplayName("ADR 0111 run_metric : upsert (le dernier gagne), lecture d'un run, dimensions, cloisonnement des locataires")
    void measures() {
        adapter.saveMeasures(A, "job-1", "r1", List.of(
                measure("dbt.nodes", 3, "count", Map.of("status", "success", "command", "run")),
                measure("dbt.nodes", 1, "count", Map.of("status", "error", "command", "run")),
                measure("run.duration_seconds", 60, "seconds", Map.of())), T0).block();
        adapter.saveMeasures(A, "job-1", "r1", List.of(measure("run.duration_seconds", 75, "seconds", Map.of())), T0).block();
        adapter.saveMeasures(B, "job-1", "r1", List.of(measure("run.duration_seconds", 5, "seconds", Map.of())), T0).block();

        List<RunMeasure> read = adapter.findMeasures(A, "r1").collectList().block();
        assertThat(read).hasSize(3);
        assertThat(read).filteredOn(m -> m.getName().equals("run.duration_seconds")).singleElement()
                .satisfies(m -> assertThat(m.getValue()).isEqualTo(75.0));
        assertThat(read).filteredOn(m -> m.getName().equals("dbt.nodes")).extracting(m -> m.getDimensions().get("status"))
                .containsExactlyInAnyOrder("success", "error");
        assertThat(adapter.findMeasures(B, "r1").collectList().block()).singleElement()
                .satisfies(m -> assertThat(m.getValue()).isEqualTo(5.0));
        assertThat(adapter.findMeasures(A, "autre-run").collectList().block()).isEmpty();
    }

    @Test
    @DisplayName("ADR 0111 série d'un job : un point par run, additive pour count, moyenne pour ratio, fenêtre from/to, noms connus")
    void series() {
        adapter.saveMeasures(A, "job-1", "r1", List.of(
                measure("dbt.nodes", 3, "count", Map.of("status", "success")),
                measure("dbt.nodes", 1, "count", Map.of("status", "error")),
                measure("qualite", 0.5, "ratio", Map.of("a", "x")),
                measure("qualite", 0.9, "ratio", Map.of("a", "y"))), T0).block();
        adapter.saveMeasures(A, "job-1", "r2", List.of(measure("dbt.nodes", 10, "count", Map.of())), T0.plusSeconds(86_400)).block();
        adapter.saveMeasures(A, "job-2", "r3", List.of(measure("dbt.nodes", 99, "count", Map.of())), T0).block();
        adapter.saveMeasures(B, "job-1", "r9", List.of(measure("dbt.nodes", 77, "count", Map.of())), T0).block();

        RunMeasure.Series nodes = adapter.findMeasureSeries(A, "job-1", "dbt.nodes", null, null, 500).block();
        assertThat(nodes.getUnit()).isEqualTo("count");
        assertThat(nodes.getPoints()).extracting(RunMeasure.Point::getRunId).containsExactly("r1", "r2");
        assertThat(nodes.getPoints()).extracting(RunMeasure.Point::getValue).containsExactly(4.0, 10.0);

        assertThat(adapter.findMeasureSeries(A, "job-1", "qualite", null, null, 500).block().getPoints())
                .singleElement().satisfies(p -> assertThat(p.getValue()).isEqualTo(0.7));
        assertThat(adapter.findMeasureSeries(A, "job-1", "dbt.nodes", T0.plusSeconds(3_600), null, 500).block().getPoints())
                .extracting(RunMeasure.Point::getRunId).containsExactly("r2");
        assertThat(adapter.findMeasureSeries(A, "job-1", "dbt.nodes", null, null, 1).block().getPoints())
                .extracting(RunMeasure.Point::getRunId).containsExactly("r2");

        RunMeasure.Names names = adapter.findMeasureNames(A, "job-1").block();
        assertThat(names.getNames()).extracting(RunMeasure.Name::getName).containsExactly("dbt.nodes", "qualite");
        assertThat(names.getNames().getFirst().getRuns()).isEqualTo(2L);
    }

    @Test
    @DisplayName("ADR 0111 : la purge à 400 jours, puis la suppression par run, job et locataire emportent les mesures")
    void measuresRetention() {
        adapter.saveMeasures(A, "job-1", "vieux", List.of(measure("m", 1, "count", Map.of())), T0.minusSeconds(86_400L * 500)).block();
        adapter.saveMeasures(A, "job-1", "r1", List.of(measure("m", 1, "count", Map.of())), T0).block();
        adapter.saveMeasures(A, "job-2", "r2", List.of(measure("m", 1, "count", Map.of())), T0).block();
        adapter.saveMeasures(B, "job-1", "r1", List.of(measure("m", 1, "count", Map.of())), T0).block();

        assertThat(adapter.purgeMeasuresBefore(T0.minusSeconds(86_400L * 400)).block()).isEqualTo(1L);
        assertThat(count("run_metric")).isEqualTo(3);
        adapter.deleteForRun(A, "r1").block();
        assertThat(count("run_metric")).isEqualTo(2);
        adapter.deleteForJobs(A, List.of("job-2")).block();
        assertThat(count("run_metric")).isEqualTo(1);
        adapter.deleteForTenant(A).block();
        assertThat(count("run_metric")).isEqualTo(1);
        adapter.deleteForTenant(B).block();
        assertThat(count("run_metric")).isZero();
    }
}
