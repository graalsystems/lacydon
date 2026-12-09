package graal.systems.app.jdbc;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.app.liquibase.GraalMigrations;
import graal.systems.core.Tenant;
import graal.systems.jdbc.cluster.ReplicaTestDatabase;
import graal.systems.system.storage.job.jdbc.R2dbcJobRepositoryAdapterImpl;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.DefaultResourceLoader;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Injection SQL relevée le 2026-10-06 : les filtres de liste ({@code status} de {@code GET /runs} et
 * {@code GET /projects/{id}/runs}, {@code type} des jobs, {@code name}, {@code owner}, {@code status} des
 * factures et transactions) étaient COLLÉS dans le SQL entre apostrophes. {@code ?status=x' or '1'='1}
 * faisait sauter le filtre ; avec un {@code union}, on lisait les lignes d'un autre locataire. Ils sont
 * désormais liés ({@code bindValues}). Contre un vrai PostgreSQL migré par Liquibase, plus une garde qui
 * lit les sources pour que la concaténation ne revienne pas.
 */
class SqlInjectionTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static ReplicaTestDatabase db;

    @BeforeAll
    static void migrate() throws Exception {
        db = ReplicaTestDatabase.create("sql_injection");
        GraalMigrations migrations = new GraalMigrations(db.dataSource(), "graal", Map.of());
        migrations.setResourceLoader(new DefaultResourceLoader());
        migrations.afterPropertiesSet();
        try (Connection connection = db.connections().open(); Statement statement = connection.createStatement()) {
            // Seules les lignes de run et de job comptent ici : les clés étrangères sont suspendues.
            statement.execute("set session_replication_role = replica");
            for (String tenant : List.of("t-inj-a", "t-inj-b")) {
                String job = UUID.randomUUID().toString();
                statement.executeUpdate("insert into s_system.job (id, tenant_id, project_id, name, scope, options, timeout_seconds, max_retries, is_continuous, created, updated) values ('"
                        + job + "', '" + tenant + "', 'p-" + tenant + "', 'job-" + tenant + "', 'user', null, 900, 0, false, now(), now())");
                statement.executeUpdate("insert into s_system.run (id, tenant_id, project_id, job_id, name, status, created, updated) values ('"
                        + UUID.randomUUID() + "', '" + tenant + "', 'p-" + tenant + "', '" + job + "', 'r', 'running', now(), now())");
            }
        }
    }

    private static Tenant tenant(String id) {
        Tenant tenant = new Tenant();
        tenant.setId(id);
        return tenant;
    }

    @Test
    @DisplayName("GET /runs?status= : une valeur hostile est une valeur, pas du SQL — aucun run d'un autre locataire")
    void runStatusIsBound() {
        R2dbcJobRepositoryAdapterImpl jobs = new R2dbcJobRepositoryAdapterImpl(db.newDatabaseClient(), JSON);
        Tenant a = tenant("t-inj-a");

        assertThat(jobs.findLatestRunsWithUserScope(a, 50, Optional.of("running")).collectList().block())
                .as("filtre légitime").hasSize(1);
        assertThat(jobs.findLatestRunsWithUserScope(a, 50, Optional.of("x' or '1'='1")).collectList().block())
                .as("le filtre ne saute plus").isEmpty();
        assertThat(jobs.findLatestRunsWithUserScope(a, 50, Optional.of("running' or tenant_id <> '")).collectList().block())
                .as("aucune ligne d'un autre locataire").isEmpty();
        assertThat(jobs.findLatestRunsByProjectWithUserScope(a, project("p-t-inj-a"), 50, Optional.of("x' or '1'='1")).collectList().block())
                .isEmpty();
    }

    @Test
    @DisplayName("GET /jobs?type= : une valeur hostile ne fait pas sauter le filtre")
    void jobTypeIsBound() {
        R2dbcJobRepositoryAdapterImpl jobs = new R2dbcJobRepositoryAdapterImpl(db.newDatabaseClient(), JSON);
        Tenant a = tenant("t-inj-a");
        // Avant le correctif, `x' or '1'='1` rendait les jobs de TOUS les locataires (le `or` l'emporte
        // sur les `and` du locataire et du scope).
        assertThat(jobs.findJobsWithUserScope(a, Optional.empty()).collectList().block()).as("sans filtre : le job de A").hasSize(1);
        assertThat(jobs.findJobsWithUserScope(a, Optional.of("x' or '1'='1")).collectList().block()).isEmpty();
    }

    private static graal.systems.system.Project project(String id) {
        graal.systems.system.Project project = new graal.systems.system.Project();
        project.setId(id);
        return project;
    }

    /** Une valeur entre apostrophes concaténée dans une requête : {@code " and x = '" + valeur + "'"}. */
    private static final Pattern CONCATENATED = Pattern.compile("=\\s*'\"\\s*\\+");

    @Test
    @DisplayName("aucun adaptateur ne colle une valeur entre apostrophes dans son SQL")
    void noValueIsConcatenatedIntoSql() throws IOException {
        List<String> found = new ArrayList<>();
        int read = 0;
        try (Stream<Path> files = Files.walk(Path.of("src/main/java"))) {
            for (Path file : files.filter(p -> p.toString().endsWith(".java")).toList()) {
                List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
                read++;
                for (int i = 0; i < lines.size(); i++) {
                    String line = lines.get(i).strip();
                    if (line.startsWith("//") || line.startsWith("*")) {
                        continue;
                    }
                    if (CONCATENATED.matcher(line).find()) {
                        found.add(file + ":" + (i + 1) + "  " + line);
                    }
                }
            }
        }
        assertThat(read).as("sources lues").isGreaterThan(500);
        assertThat(found).as("valeurs concaténées dans du SQL").isEmpty();
    }
}
