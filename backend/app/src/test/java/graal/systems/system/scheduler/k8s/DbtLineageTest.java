package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.common.FreemarkerRenderer;
import graal.systems.system.DbtOptions;
import graal.systems.system.JobRun;
import graal.systems.system.RunMeasures;
import graal.systems.system.port.LineageManagerInputPort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Le lignage OpenLineage d'un run dbt (2026-11-04) : {@code dbt.run.sh.ftl} rendu, joué en vrai bash dans un
 * dossier du test, avec un {@code dbt} simulé qui écrit le {@code manifest.json} et le {@code run_results.json}
 * d'un {@code dbt build} ; les lignes {@code GRAAL_OPENLINEAGE} sont relues par {@link RunArtifacts}, comme
 * {@code RunEventWatcher} le fait à la fin du Job. Les jeux sont nommés comme openlineage-dbt 1.55 pour un
 * adaptateur postgres. Et l'émission ne change jamais le code de sortie du run.
 */
class DbtLineageTest {

    private static final Path BASH = Path.of("/bin/bash");
    private static final String NS = "postgres://pg.example.internal:5432";
    private static final String PASSWORD = "mot-de-passe-qui-ne-doit-pas-sortir";

    static final String PROJECT = """
            name: c360
            version: "1.0.0"
            profile: c360
            """;

    static final String PROFILES = """
            c360:
              target: prod
              outputs:
                dev:
                  type: postgres
                  host: "{{ env_var('POSTGRES_HOST') }}"
                  port: "{{ env_var('POSTGRES_PORT', '5432') | as_number }}"
                  user: dbt
                  password: "{{ env_var('POSTGRES_DBT_PASSWORD') }}"
                  dbname: analytics
                  schema: staging
                  threads: 1
            """;

    /** Deux modèles et un troisième en échec, une source renommée (identifier), une seed, deux tests. */
    static final String MANIFEST = """
            {"metadata": {"dbt_schema_version": "https://schemas.getdbt.com/dbt/manifest/v12.json", "dbt_version": "1.11.15"},
             "nodes": {
              "model.c360.stg_orders": {"unique_id": "model.c360.stg_orders", "resource_type": "model", "name": "stg_orders",
                "alias": "stg_orders", "database": "analytics", "schema": "staging", "description": "Commandes nettoyées",
                "meta": {"owner": "data"}, "columns": {"id": {"name": "id", "data_type": "integer", "description": "clé"}},
                "compiled_code": "select id from \\"analytics\\".\\"raw\\".\\"orders_v2\\""},
              "model.c360.customers": {"unique_id": "model.c360.customers", "resource_type": "model", "name": "customers",
                "alias": "dim_customers", "database": "analytics", "schema": "marts", "columns": {}},
              "model.c360.broken": {"unique_id": "model.c360.broken", "resource_type": "model", "name": "broken",
                "alias": "broken", "database": "analytics", "schema": "marts", "columns": {}},
              "model.c360.after_broken": {"unique_id": "model.c360.after_broken", "resource_type": "model", "name": "after_broken",
                "alias": "after_broken", "database": "analytics", "schema": "marts", "columns": {}},
              "seed.c360.countries": {"unique_id": "seed.c360.countries", "resource_type": "seed", "name": "countries",
                "alias": "countries", "database": "analytics", "schema": "raw", "columns": {}},
              "test.c360.not_null_stg_orders_id.abc": {"unique_id": "test.c360.not_null_stg_orders_id.abc", "resource_type": "test",
                "name": "not_null_stg_orders_id", "database": "analytics", "schema": "staging_dbt_test__audit",
                "config": {"severity": "ERROR"}, "test_metadata": {"name": "not_null", "kwargs": {"column_name": "id"}}},
              "test.c360.assert_positive": {"unique_id": "test.c360.assert_positive", "resource_type": "test",
                "name": "assert_positive", "database": "analytics", "schema": "staging_dbt_test__audit",
                "config": {"severity": "warn"}}
             },
             "sources": {"source.c360.raw.orders": {"unique_id": "source.c360.raw.orders", "name": "orders", "identifier": "orders_v2",
                "database": "analytics", "schema": "raw", "columns": {}}},
             "parent_map": {
              "model.c360.stg_orders": ["source.c360.raw.orders"],
              "model.c360.customers": ["model.c360.stg_orders", "seed.c360.countries"],
              "model.c360.broken": ["model.c360.stg_orders"],
              "model.c360.after_broken": ["model.c360.broken"],
              "test.c360.not_null_stg_orders_id.abc": ["model.c360.stg_orders"],
              "test.c360.assert_positive": ["model.c360.customers"]}}
            """;

    static final String RUN_RESULTS = """
            {"metadata": {"dbt_version": "1.11.15"}, "args": {"which": "build"}, "elapsed_time": 3.2, "results": [
              {"unique_id": "seed.c360.countries", "status": "success", "timing": []},
              {"unique_id": "model.c360.stg_orders", "status": "success", "adapter_response": {"rows_affected": 42},
               "timing": [{"name": "execute", "started_at": "2026-11-04T08:00:00Z", "completed_at": "2026-11-04T08:00:01Z"}]},
              {"unique_id": "model.c360.customers", "status": "success", "timing": []},
              {"unique_id": "model.c360.broken", "status": "error", "message": "relation absente", "timing": []},
              {"unique_id": "model.c360.after_broken", "status": "skipped", "timing": []},
              {"unique_id": "test.c360.not_null_stg_orders_id.abc", "status": "pass", "failures": 0, "timing": []},
              {"unique_id": "test.c360.assert_positive", "status": "warn", "failures": 3, "timing": []}]}
            """;

    private final FreemarkerRenderer renderer = new FreemarkerRenderer(Optional.empty());
    @TempDir
    Path dir;

    @BeforeEach
    void requirements() {
        assumeTrue(Files.isExecutable(BASH), "bash absent");
        assumeTrue(pythonWithDbtDependencies(), "python3 avec PyYAML et Jinja2 (les dépendances de dbt-core) absent");
    }

    private static boolean pythonWithDbtDependencies() {
        try {
            // -s : sans le site de l'utilisateur, comme le script joué plus bas (HOME y est un dossier temporaire). Sans
            // lui, un PyYAML/Jinja2 installé dans ~/.local passait ce contrôle puis manquait au script : rouge au lieu de
            // sauté (mesuré le 2026-11-05).
            Process p = new ProcessBuilder("python3", "-s", "-c", "import yaml, jinja2").redirectErrorStream(true).start();
            return p.waitFor(30, TimeUnit.SECONDS) && p.exitValue() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    record Result(int exit, String output) {
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> events() {
            Object events = RunArtifacts.parse(this.output).get(LineageManagerInputPort.OPENLINEAGE);
            return events == null ? List.of() : (List<Map<String, Object>>) events;
        }
    }

    /** Le gabarit rendu, chemins redirigés dans le dossier du test, {@code dbt} simulé (sortie {@code dbtExit}). */
    private Result run(String profiles, int dbtExit) throws Exception {
        return run(profiles, dbtExit, MANIFEST, RUN_RESULTS);
    }

    private Result run(String profiles, int dbtExit, String manifest, String runResults) throws Exception {
        DbtOptions options = (DbtOptions) TemplateModels.options("dbt");
        options.setCommand("build");
        options.setTarget("dev");
        Map<String, Object> root = TemplateModels.prepared(TemplateModels.job(options));
        ((JobRun) root.get("run")).setParameters(List.of());
        ((graal.systems.system.Job) root.get("job")).setParameters(List.of());
        String runSh = this.renderer.renderFromTemplateAsString("dbt.run.sh.ftl", root);

        Path workspace = Files.createDirectories(this.dir.resolve("workspace"));
        Path tmp = Files.createDirectories(this.dir.resolve("tmp"));
        Path project = Files.createDirectories(workspace.resolve("project"));
        Files.writeString(project.resolve("dbt_project.yml"), PROJECT);
        Files.writeString(project.resolve("profiles.yml"), profiles);
        Path fixtures = Files.createDirectories(this.dir.resolve("fixtures"));
        Files.writeString(fixtures.resolve("manifest.json"), manifest);
        Files.writeString(fixtures.resolve("run_results.json"), runResults);

        String sandboxed = Pattern.compile("/workspace|/tmp/").matcher(runSh).replaceAll(m -> Matcher.quoteReplacement(
                m.group().equals("/workspace") ? workspace.toString() : tmp + "/"));
        // dbt simulé : les artefacts d'un `dbt build` dans DBT_TARGET_PATH, puis le code de sortie demandé.
        String fake = "dbt() { echo \"dbt simulé : $*\"; cp " + fixtures + "/manifest.json " + fixtures
                + "/run_results.json \"$DBT_TARGET_PATH\"/; return " + dbtExit + "; }\n";
        Path script = this.dir.resolve("run.sh");
        Files.writeString(script, sandboxed.replaceFirst("#!/bin/bash\n", "#!/bin/bash\n" + Matcher.quoteReplacement(fake)),
                StandardCharsets.UTF_8);

        ProcessBuilder builder = new ProcessBuilder(BASH.toString(), script.toString()).directory(this.dir.toFile()).redirectErrorStream(true);
        Map<String, String> env = builder.environment();
        env.put("HOME", this.dir.toString());
        env.put("POSTGRES_HOST", "pg.example.internal");
        env.put("POSTGRES_DBT_PASSWORD", PASSWORD);
        env.put("GRAAL_TENANT", "tenant-a");
        env.put("GRAAL_JOB", "job-id");
        env.put("GRAAL_RUN", "6c1d3f2e-7a4b-4c5d-9e8f-0a1b2c3d4e5f");
        Process process = builder.start();
        process.getOutputStream().close();
        String out = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(process.waitFor(120, TimeUnit.SECONDS)).isTrue();
        return new Result(process.exitValue(), out);
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> list(Object value) {
        return value == null ? List.of() : (List<Map<String, Object>>) value;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object value) {
        return (Map<String, Object>) value;
    }

    private static Map<String, Object> byJob(List<Map<String, Object>> events, String name) {
        return events.stream().filter(e -> name.equals(map(e.get("job")).get("name"))).findFirst()
                .orElseThrow(() -> new AssertionError("pas d'événement pour le job " + name));
    }

    private static List<String> names(Object datasets) {
        List<String> names = new ArrayList<>();
        for (Map<String, Object> d : list(datasets)) {
            assertThat(d.get("namespace")).isEqualTo(NS);
            names.add((String) d.get("name"));
        }
        return names;
    }

    @Test
    @DisplayName("dbt build : modèles, sources et tests en événements OpenLineage nommés comme openlineage-dbt, code de dbt rendu tel quel")
    void aDbtBuildEmitsItsLineage() throws Exception {
        Result result = run(PROFILES, 1);

        assertThat(result.exit()).as(result.output()).isEqualTo(1);
        assertThat(result.output()).as("jamais le mot de passe du profil").doesNotContain(PASSWORD);
        List<Map<String, Object>> events = result.events();
        assertThat(events).as(result.output()).hasSize(8);

        // le run graal encadre les nœuds : START puis FAIL (dbt a rendu 1)
        assertThat(events.getFirst()).containsEntry("eventType", "START");
        assertThat(map(events.getFirst().get("job"))).containsEntry("namespace", "tenant-a").containsEntry("name", "job-id");
        assertThat(map(events.getFirst().get("run"))).containsEntry("runId", "6c1d3f2e-7a4b-4c5d-9e8f-0a1b2c3d4e5f");
        assertThat(events.getLast()).containsEntry("eventType", "FAIL");
        assertThat(map(events.getLast().get("job"))).containsEntry("name", "job-id");

        // modèle : namespace postgres://hôte:port, <base>.<schéma>.<alias>, source par son identifier
        Map<String, Object> staging = byJob(events, "analytics.staging.c360.stg_orders.build.run");
        assertThat(staging).containsEntry("eventType", "COMPLETE").containsEntry("eventTime", "2026-11-04T08:00:01Z");
        assertThat(names(staging.get("inputs"))).containsExactly("analytics.raw.orders_v2");
        assertThat(names(staging.get("outputs"))).containsExactly("analytics.staging.stg_orders");
        Map<String, Object> written = list(staging.get("outputs")).getFirst();
        assertThat(map(map(written.get("facets")).get("schema")).get("fields")).isEqualTo(
                List.of(Map.of("name", "id", "type", "integer", "description", "clé")));
        assertThat(map(map(written.get("outputFacets")).get("outputStatistics"))).containsEntry("rowCount", 42);
        assertThat(map(map(map(staging.get("job")).get("facets")).get("sql")).get("query")).asString().contains("orders_v2");
        assertThat(map(map(staging.get("run")).get("facets")).get("parent")).isNotNull();

        // l'alias l'emporte sur le nom ; une seed parente n'est pas une entrée (comme openlineage-dbt)
        Map<String, Object> customers = byJob(events, "analytics.marts.c360.customers.build.run");
        assertThat(names(customers.get("inputs"))).containsExactly("analytics.staging.stg_orders");
        assertThat(names(customers.get("outputs"))).containsExactly("analytics.marts.dim_customers");

        // un modèle en échec : FAIL, ses entrées, aucune sortie ; un modèle sauté : rien
        Map<String, Object> broken = byJob(events, "analytics.marts.c360.broken.build.run");
        assertThat(broken).containsEntry("eventType", "FAIL");
        assertThat(list(broken.get("outputs"))).isEmpty();
        assertThat(events).noneMatch(e -> String.valueOf(map(e.get("job")).get("name")).contains("after_broken"));

        // tests : assertions sur le jeu testé, une sévérité warn ne fait pas échouer
        Map<String, Object> tested = byJob(events, "analytics.staging.c360.stg_orders.build.test");
        assertThat(tested).containsEntry("eventType", "COMPLETE");
        Map<String, Object> input = list(tested.get("inputs")).getFirst();
        assertThat(input).containsEntry("name", "analytics.staging.stg_orders");
        assertThat(list(map(map(input.get("inputFacets")).get("dataQualityAssertions")).get("assertions")))
                .singleElement().satisfies(a -> assertThat(a).containsEntry("assertion", "not_null")
                        .containsEntry("column", "id").containsEntry("success", true).containsEntry("actual", "0"));
        assertThat(byJob(events, "analytics.marts.c360.customers.build.test")).containsEntry("eventType", "COMPLETE");
        assertThat(byJob(events, "test.c360.assert_positive")).containsEntry("eventType", "COMPLETE");

        assertThat(result.output()).contains("dbt : lignage OpenLineage, 8 événement(s), namespace " + NS);
        // les lignes de la plateforme restent : résultats, rapport, puis le lignage
        assertThat(result.output()).contains("GRAAL_RUN_RESULTS ").contains("GRAAL_RUN_REPORT ");
    }

    @Test
    @DisplayName("ADR 0111 : dbt build déclare ses mesures (GRAAL_RUN_METRICS), relues par RunArtifacts, sans toucher au code de sortie")
    void aDbtBuildDeclaresItsMeasures() throws Exception {
        Result result = run(PROFILES, 1);

        assertThat(result.exit()).as(result.output()).isEqualTo(1);
        assertThat(result.output()).contains("GRAAL_RUN_METRICS ").doesNotContain(PASSWORD);
        RunMeasures.Declared declared = (RunMeasures.Declared) RunArtifacts.parse(result.output()).get(RunMeasures.ARTIFACT);
        assertThat(declared).as(result.output()).isNotNull();
        assertThat(declared.ignored()).isZero();
        Map<String, Double> nodes = new LinkedHashMap<>();
        declared.points().stream().filter(p -> p.getName().equals("dbt.nodes"))
                .forEach(p -> nodes.put(p.getDimensions().get("status"), p.getValue()));
        assertThat(nodes).containsEntry("success", 3.0).containsEntry("error", 1.0).containsEntry("skipped", 1.0)
                .containsEntry("pass", 1.0).containsEntry("warn", 1.0);
        assertThat(declared.points()).allSatisfy(p -> assertThat(p.getDimensions()).containsEntry("command", "build"));
    }

    @Test
    @DisplayName("un profil illisible pour le lignage (sans hôte) : aucun événement, une ligne qui le dit, le run reste vert")
    void anEmissionFailureNeverFailsTheRun() throws Exception {
        Result result = run(PROFILES.replace("host: \"{{ env_var('POSTGRES_HOST') }}\"", "sans_host: oui"), 0);

        assertThat(result.exit()).as(result.output()).isZero();
        assertThat(result.events()).isEmpty();
        assertThat(result.output()).contains("dbt : lignage OpenLineage non émis (KeyError").contains("Exit with status 0");
    }

    @Test
    @DisplayName("une variable d'environnement absente du profil : aucun événement, le code de dbt rendu tel quel")
    void aMissingEnvironmentVariableIsNotAFailure() throws Exception {
        Result result = run(PROFILES.replace("env_var('POSTGRES_HOST')", "env_var('ABSENTE_DU_RUN')"), 2);

        assertThat(result.exit()).as(result.output()).isEqualTo(2);
        assertThat(result.events()).isEmpty();
        assertThat(result.output()).contains("dbt : lignage OpenLineage non émis").doesNotContain(PASSWORD);
    }

    @Test
    @DisplayName("borné : au plus 400 lignes, le FAIL/COMPLETE du run graal toujours en dernier")
    void theEmissionIsBounded() throws Exception {
        // 450 modèles exécutés : 452 événements possibles, 400 imprimés, la fin du run gardée
        StringBuilder nodes = new StringBuilder();
        StringBuilder results = new StringBuilder();
        for (int i = 0; i < 450; i++) {
            nodes.append(i == 0 ? "" : ",").append("\"model.c360.m").append(i).append("\": {\"unique_id\": \"model.c360.m").append(i)
                    .append("\", \"name\": \"m").append(i).append("\", \"alias\": \"m").append(i)
                    .append("\", \"database\": \"analytics\", \"schema\": \"marts\", \"columns\": {}}");
            results.append(i == 0 ? "" : ",").append("{\"unique_id\": \"model.c360.m").append(i).append("\", \"status\": \"success\", \"timing\": []}");
        }
        Map<String, String> big = new LinkedHashMap<>();
        big.put("manifest.json", "{\"metadata\": {}, \"nodes\": {" + nodes + "}, \"sources\": {}, \"parent_map\": {}}");
        big.put("run_results.json", "{\"args\": {\"which\": \"run\"}, \"results\": [" + results + "]}");
        Result result = run(PROFILES, 0, big.get("manifest.json"), big.get("run_results.json"));

        assertThat(result.exit()).as(result.output()).isZero();
        assertThat(result.output().lines().filter(l -> l.startsWith(RunArtifacts.LINEAGE)).count()).isEqualTo(400);
        assertThat(result.output()).contains("52 non émis (plafond)");
        List<Map<String, Object>> events = result.events();
        assertThat(events.getLast()).containsEntry("eventType", "COMPLETE");
        assertThat(map(events.getLast().get("job"))).containsEntry("name", "job-id");
    }

}
